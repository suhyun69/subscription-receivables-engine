package com.example.subscription.billing.application;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/** 회차와 청구 문서의 저장. 문서는 추가만 하고, 문서마다 변경 이력과 이벤트를 남긴다. */
@Service
class BillingCommandService implements BillingCommands {

    private final BillingRecords records;
    private final SubscriptionQueries subscriptions;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    BillingCommandService(BillingRecords records, SubscriptionQueries subscriptions, JdbcClient jdbc, JsonMapper json) {
        this.records = records;
        this.subscriptions = subscriptions;
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * {@inheritDoc}
     *
     * <p>시작일이 그대로면 저장된 자동결제 예정일을 유지한다. 다시 계산해도 사람이 옮긴 예정일이 사라지지 않는다.
     */
    @Override
    @TlaAction("R03.CreateCycle")
    public BillingCycle upsertPlanned(OperationContext context, SubscriptionId subscriptionId, CyclePlan plan) {
        requireOwner(context, subscriptionId);
        BillingCycle before = records.cycleByNumber(subscriptionId, plan.cycleNumber()).orElse(null);
        if (before != null) {
            requirePlanned(before);
        }
        boolean overlaps = records.cyclesOf(subscriptionId).stream()
                .filter(other -> other.plan().cycleNumber() != plan.cycleNumber())
                .map(other -> other.plan().period())
                .anyMatch(other -> other.start().isBefore(plan.period().end()) && plan.period().start().isBefore(other.end()));
        if (overlaps) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "다른 회차와 이용기간이 겹친다: " + plan.period());
        }
        boolean sameStart = before != null && before.plan().billingDate().equals(plan.billingDate());
        LocalDate collectionDate = sameStart ? before.plan().collectionDate() : plan.collectionDate();
        CycleId id = before == null ? CycleId.newId() : before.id();
        jdbc.sql("""
                INSERT INTO billing_cycles (id, subscription_id, cycle_number, kind, service_start, service_end,
                    reference_start, reference_end, billing_date, due_date, collection_date, status, created_at, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PLANNED', ?, 0)
                ON CONFLICT (subscription_id, cycle_number) DO UPDATE SET kind = EXCLUDED.kind,
                    service_start = EXCLUDED.service_start, service_end = EXCLUDED.service_end,
                    reference_start = EXCLUDED.reference_start, reference_end = EXCLUDED.reference_end,
                    billing_date = EXCLUDED.billing_date, due_date = EXCLUDED.due_date,
                    collection_date = EXCLUDED.collection_date, version = billing_cycles.version + 1""")
                .params(id.value(), subscriptionId.value(), plan.cycleNumber(), plan.stub() ? "STUB" : "REGULAR",
                        plan.period().start(), plan.period().end(), plan.reference().start(), plan.reference().end(),
                        plan.billingDate(), plan.dueDate(), collectionDate, SqlTime.toSql(context.recordedAt()))
                .update();
        BillingCycle after = records.cycle(id);
        auditCycle(context, "CYCLE_PLANNED", before, after);
        return after;
    }

    /** 자동결제 예정일만 바꾼다. 회차 번호, 이용기간, 납부기한은 그대로다(R02-03, R03-01). */
    @TlaAction({"R02.MoveCollect", "R03.MoveBillDate"})
    BillingCycle moveCollectionDate(OperationContext context, BillingCycle cycle, LocalDate collectionDate) {
        requireOwner(context, cycle.subscriptionId());
        jdbc.sql("UPDATE billing_cycles SET collection_date = ?, version = version + 1 WHERE id = ?")
                .params(collectionDate, cycle.id().value()).update();
        BillingCycle after = records.cycle(cycle.id());
        auditCycle(context, "COLLECTION_DATE_MOVED", cycle, after);
        return after;
    }

    /**
     * {@inheritDoc}
     *
     * <p>자동결제 예정일이 이미 지났으면 확정한 날로 바꾼다.
     */
    @Override
    public Invoice finalizeCycle(OperationContext context, CycleId cycleId, SubscriptionTerm term, Integer discountOrdinal,
            LocalDate dueDate, PricedCharge charge) {
        BillingCycle before = ownedCycle(context, cycleId);
        requirePlanned(before);
        LocalDate today = context.today();
        if (today.isBefore(before.plan().billingDate())) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "아직 시작하지 않은 회차는 확정할 수 없다");
        }
        if (dueDate.isBefore(today)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "납부기한은 확정한 날보다 빠를 수 없다");
        }
        if (discountOrdinal != null && term.discountPolicyId() == null) {
            throw new IllegalArgumentException("할인이 없는 계약인데 할인 회차가 있다: " + discountOrdinal);
        }
        jdbc.sql("""
                UPDATE billing_cycles SET status = 'FINALIZED', term_id = ?, discount_ordinal = ?, finalized_on = ?,
                    due_date = ?, collection_date = greatest(collection_date, ?), version = version + 1
                WHERE id = ?""")
                .params(term.id(), discountOrdinal, today, dueDate, today, cycleId.value()).update();
        auditCycle(context, "CYCLE_FINALIZED", before, records.cycle(cycleId));

        Map<String, Object> input = new TreeMap<>(charge.input());
        input.put("termId", term.id().toString());
        input.put("billingPolicyId", term.billingPolicyId().value().toString());
        if (term.discountPolicyId() != null) {
            input.put("discountPolicyId", term.discountPolicyId().value().toString());
        }
        var id = InvoiceId.newId();
        return issue(context, new Draft(id, cycleId, Invoice.Kind.ORIGINAL, charge.total(), dueDate, id, null, null,
                saveSnapshot(context, input, charge), null, charge.lines()));
    }

    @Override
    public Invoice addDebitNote(OperationContext context, CycleId cycleId, LocalDate dueDate, List<InvoiceLine> lines,
            String reason) {
        ownedCycle(context, cycleId);
        Money amount = lines.stream().map(InvoiceLine::amount).reduce(Money.ZERO, Money::plus);
        requirePositive(amount);
        return issue(context, new Draft(InvoiceId.newId(), cycleId, Invoice.Kind.DEBIT_NOTE, amount, dueDate,
                requireEffective(cycleId).rootId(), null, null, null, requireReason(reason), lines));
    }

    @Override
    public Invoice addCreditNote(OperationContext context, CycleId cycleId, Money amount, String reason) {
        ownedCycle(context, cycleId);
        requirePositive(amount);
        return issue(context, new Draft(InvoiceId.newId(), cycleId, Invoice.Kind.CREDIT_NOTE, amount.negate(), null,
                requireEffective(cycleId).rootId(), null, null, null, requireReason(reason),
                adjustment(amount.negate(), "차감")));
    }

    @Override
    public Invoice addVoidNote(OperationContext context, InvoiceId target, Money remaining, String reason) {
        Invoice voided = records.invoice(target);
        ownedCycle(context, voided.cycleId());
        if (!requireEffective(voided.cycleId()).id().equals(target)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "유효한 원본이나 대체 청구만 취소할 수 있다");
        }
        if (remaining.negative()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "취소할 금액은 0원 이상이어야 한다");
        }
        return issue(context, new Draft(InvoiceId.newId(), voided.cycleId(), Invoice.Kind.VOID_NOTE, remaining.negate(),
                null, voided.rootId(), target, null, null, requireReason(reason),
                adjustment(remaining.negate(), "청구 취소")));
    }

    @Override
    public Invoice addReplacement(OperationContext context, InvoiceId voided, LocalDate dueDate, PricedCharge charge,
            String reason) {
        Invoice original = records.invoice(voided);
        ownedCycle(context, original.cycleId());
        List<Invoice> documents = records.invoicesOf(original.cycleId());
        if (documents.stream().noneMatch(document -> voided.equals(document.voidsId()))) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "취소되지 않은 청구는 대체할 수 없다");
        }
        if (documents.stream().anyMatch(document -> voided.equals(document.replacesId()))) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 대체된 청구다");
        }
        return issue(context, new Draft(InvoiceId.newId(), original.cycleId(), Invoice.Kind.REPLACEMENT, charge.total(),
                dueDate, original.rootId(), null, voided, saveSnapshot(context, charge.input(), charge),
                requireReason(reason), charge.lines()));
    }

    @Override
    public void recordPlanChange(OperationContext context, ChangeId changeId, PlanChangeKind kind, Money amount,
            InvoiceId invoiceId) {
        if ((kind == PlanChangeKind.NEXT_CYCLE) != (invoiceId == null)) {
            throw new IllegalArgumentException("다음 회차 반영에만 청구 문서가 없다: " + kind);
        }
        if (invoiceId != null) {
            ownedCycle(context, records.invoice(invoiceId).cycleId());
        }
        int saved = jdbc.sql("""
                INSERT INTO plan_change_settlements (change_id, kind, amount, invoice_id, operation_id)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (change_id) DO NOTHING""")
                .params(changeId.value(), kind.name(), amount.amount(), invoiceId == null ? null : invoiceId.value(),
                        context.id().value())
                .update();
        if (saved == 0) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 금액을 처리한 요금제 변경이다");
        }
        record Settlement(PlanChangeKind kind, Money amount, InvoiceId invoiceId) {
        }
        context.audit(new AuditEntry("PLAN_CHANGE_SETTLED", "ScheduledChange", changeId.value(), null,
                new Settlement(kind, amount, invoiceId), context.today()));
    }

    private record Draft(InvoiceId id, CycleId cycleId, Invoice.Kind kind, Money amount, LocalDate dueDate, InvoiceId rootId,
            InvoiceId voidsId, InvoiceId replacesId, UUID snapshotId, String reason, List<InvoiceLine> lines) {
    }

    private Invoice issue(OperationContext context, Draft draft) {
        LocalDate issuedOn = context.today();
        long sequence = jdbc.sql("SELECT nextval('invoice_document_seq')").query(Long.class).single();
        String documentNo = "INV-%s-%010d".formatted(issuedOn.format(DateTimeFormatter.BASIC_ISO_DATE), sequence);
        jdbc.sql("""
                INSERT INTO invoices (id, cycle_id, document_no, kind, amount, due_date, root_id, voids_id, replaces_id,
                                      snapshot_id, reason, operation_id, issued_on, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(draft.id().value(), draft.cycleId().value(), documentNo, draft.kind().name(), draft.amount().amount(),
                        draft.dueDate(), draft.rootId().value(), value(draft.voidsId()), value(draft.replacesId()),
                        draft.snapshotId(), draft.reason(), context.id().value(), issuedOn, SqlTime.toSql(context.recordedAt()))
                .update();
        int number = 0;
        for (InvoiceLine line : draft.lines()) {
            jdbc.sql("""
                    INSERT INTO invoice_lines (invoice_id, line_no, type, amount, quantity_days, denominator_days, description)
                    VALUES (?, ?, ?, ?, ?, ?, ?)""")
                    .params(draft.id().value(), ++number, line.type().name(), line.amount().amount(), line.quantityDays(),
                            line.denominatorDays(), line.description())
                    .update();
        }
        Invoice invoice = records.invoice(draft.id());
        context.audit(new AuditEntry(invoice.kind() + "_ISSUED", "Invoice", invoice.id().value(), null, invoice, issuedOn));
        context.publish(new DomainEvent(eventType(invoice.kind()), invoice.id().value(), Map.of(
                "cycleId", invoice.cycleId().value(), "rootId", invoice.rootId().value(), "documentNo", documentNo,
                "kind", invoice.kind(), "amountMinor", invoice.amount().amount(), "currency", "KRW", "issuedOn", issuedOn)));
        return invoice;
    }

    private static EventType eventType(Invoice.Kind kind) {
        return switch (kind) {
            case ORIGINAL, REPLACEMENT -> EventType.INVOICE_ISSUED;
            case DEBIT_NOTE, CREDIT_NOTE -> EventType.INVOICE_ADJUSTED;
            case VOID_NOTE -> EventType.INVOICE_VOIDED;
        };
    }

    private UUID saveSnapshot(OperationContext context, Map<String, Object> input, PricedCharge charge) {
        record Output(Money total, List<InvoiceLine> lines) {
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO pricing_snapshots (id, input, output, algorithm_version, created_at)
                VALUES (?, ?::jsonb, ?::jsonb, ?, ?)""")
                .params(id, json.writeValueAsString(input), json.writeValueAsString(new Output(charge.total(), charge.lines())),
                        StandardCycleCalculator.ALGORITHM_VERSION, SqlTime.toSql(context.recordedAt()))
                .update();
        return id;
    }

    private BillingCycle ownedCycle(OperationContext context, CycleId id) {
        BillingCycle cycle = records.cycle(id);
        requireOwner(context, cycle.subscriptionId());
        return cycle;
    }

    private void requireOwner(OperationContext context, SubscriptionId subscriptionId) {
        context.requireCustomer(subscriptions.get(subscriptionId).customerId());
    }

    private Invoice requireEffective(CycleId cycleId) {
        return records.effectiveInvoice(cycleId).orElseThrow(
                () -> new BusinessException(ErrorCode.INVALID_STATE, "유효한 청구가 없는 회차다"));
    }

    private static void requirePlanned(BillingCycle cycle) {
        if (cycle.finalized()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 확정한 회차다: " + cycle.plan().cycleNumber());
        }
    }

    private static void requirePositive(Money amount) {
        if (!amount.positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "금액은 0원보다 커야 한다");
        }
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
        return reason;
    }

    private static List<InvoiceLine> adjustment(Money amount, String description) {
        return List.of(new InvoiceLine(InvoiceLine.Type.ADJUSTMENT, amount, null, null, description));
    }

    private static UUID value(InvoiceId id) {
        return id == null ? null : id.value();
    }

    private static void auditCycle(OperationContext context, String action, BillingCycle before, BillingCycle after) {
        context.audit(new AuditEntry(action, "BillingCycle", after.id().value(), before, after, after.plan().billingDate()));
    }
}
