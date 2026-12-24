package com.example.subscription.finance.adjustment;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.ReceivableEvents;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import org.springframework.stereotype.Component;

/**
 * 청구 취소와 재발행. 취소하면서 함께 재발행하거나, 이미 취소한 청구를 나중에 재발행한다.
 * 취소는 추가 청구와 차감까지 합친 순확정액 전부가 대상이고, 받은 돈은 미충당으로 돌린다(Q22).
 */
@Component
class InvoiceCorrectionAction implements AdjustmentAction<InvoiceCorrectionAction.InvoiceCorrection> {

    /**
     * @param invoiceId   취소하거나 대체할 원본이나 대체 청구
     * @param voiding     이번에 취소하는가. 아니면 이미 취소한 청구를 재발행한다
     * @param replacement 재발행하지 않으면 {@code null}
     */
    record InvoiceCorrection(InvoiceId invoiceId, boolean voiding, Replacement replacement) {
    }

    /**
     * 대체 청구.
     *
     * @param dueDate    납부기한. 지금 기한보다 빠를 수 없다
     * @param reallocate 취소하면서 풀린 돈을 대체 청구에 충당하는가(Q22)
     */
    record Replacement(List<InvoiceLine> lines, LocalDate dueDate, boolean reallocate) {

        Money total() {
            return lines.stream().map(InvoiceLine::amount).reduce(Money.ZERO, Money::plus);
        }
    }

    private enum Status { EFFECTIVE, VOIDED, REPLACED, NOT_CORRECTABLE }

    private final BillingQueries invoices;
    private final BillingCommands billing;
    private final ReceivableQueries receivables;
    private final ReceivableLedger ledger;
    private final ExcessRelease excess;
    private final Settlement settlement;
    private final SubscriptionQueries subscriptions;
    private final CollectionSchedule schedule;

    InvoiceCorrectionAction(BillingQueries invoices, BillingCommands billing, ReceivableQueries receivables,
            ReceivableLedger ledger, ExcessRelease excess, Settlement settlement, SubscriptionQueries subscriptions,
            CollectionSchedule schedule) {
        this.invoices = invoices;
        this.billing = billing;
        this.receivables = receivables;
        this.ledger = ledger;
        this.excess = excess;
        this.settlement = settlement;
        this.subscriptions = subscriptions;
        this.schedule = schedule;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.VOID_INVOICE;
    }

    @Override
    public Class<InvoiceCorrection> proposalType() {
        return InvoiceCorrection.class;
    }

    @Override
    public void validate(OperationContext context, InvoiceCorrection proposal) {
        Receivable receivable = receivableOf(proposal.invoiceId());
        context.requireCustomer(receivable.customerId());
        if (proposal.replacement() != null) {
            requireValid(proposal.replacement(), receivable);
        }
        if (!proposal.voiding() && (proposal.replacement() == null || proposal.replacement().reallocate())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST,
                    "이미 취소한 청구를 재발행할 때는 대체 청구가 있어야 하고, 충당은 따로 한다");
        }
        effect(proposal);
    }

    /** 금액이 그대로여도 청구가 이미 취소되거나 대체됐으면 다시 승인받는다. */
    @Override
    public String observedState(InvoiceCorrection proposal) {
        return receivableOf(proposal.invoiceId()).observedState() + ",invoice=" + status(proposal.invoiceId());
    }

    @Override
    public AdjustmentEffect effect(InvoiceCorrection proposal) {
        Status required = proposal.voiding() ? Status.EFFECTIVE : Status.VOIDED;
        Status status = status(proposal.invoiceId());
        if (status != required) {
            throw new BusinessException(ErrorCode.INVALID_STATE, proposal.voiding()
                    ? "유효한 원본이나 대체 청구만 취소할 수 있다: " + status
                    : "취소되고 아직 대체되지 않은 청구만 재발행할 수 있다: " + status);
        }
        var voided = AdjustmentEffect.reducePrincipal(receivableOf(proposal.invoiceId()), Money.ZERO);
        Replacement replacement = proposal.replacement();
        return replacement == null ? voided : voided.thenReissue(replacement.total(), replacement.reallocate());
    }

    @Override
    public void execute(OperationContext context, InvoiceCorrection proposal) {
        Receivable before = receivableOf(proposal.invoiceId());
        AdjustmentEffect effect = effect(proposal);
        if (proposal.voiding()) {
            List<ExcessRelease.Released> released = excess.release(context, effect);
            voidInvoice(context, before, proposal.invoiceId());
            if (proposal.replacement() != null) {
                reissue(context, before.id(), proposal);
                excess.allocateAgain(context, before.id(), released, effect.reallocated());
            }
        } else {
            reissue(context, before.id(), proposal);
        }
        Receivable after = receivables.get(before.id());
        if (proposal.replacement() != null && after.balance().positive()) {
            collectAgain(context, after);
        }
        if (before.balance().positive()) {
            settlement.restoreIfCleared(context, before.subscriptionId());
        }
        Adjustment adjustment = !proposal.voiding() ? Adjustment.REISSUE
                : proposal.replacement() == null ? Adjustment.VOID : Adjustment.VOID_AND_REISSUE;
        ReceivableEvents.adjusted(context, adjustment, before, after);
    }

    /** 재발행한 날에 남은 횟수 안에서 자동결제를 다시 예약한다(Q37). 회수 정책은 그 회차를 확정한 계약의 것이다. */
    private void collectAgain(OperationContext context, Receivable receivable) {
        LocalDate serviceStart = invoices.cycle(receivable.cycleId()).plan().period().start();
        schedule.reopen(context, receivable.id(), receivable.customerId(),
                subscriptions.termOn(receivable.subscriptionId(), serviceStart).dunningPolicyId(), context.today());
    }

    @TlaAction("R03.Void")
    private void voidInvoice(OperationContext context, Receivable receivable, InvoiceId target) {
        Invoice note = billing.addVoidNote(context, target, receivable.principal(), context.reason());
        if (receivable.principal().positive()) {
            ledger.post(context, receivable.id(), NewMovement.ofInvoice(MovementKind.VOID, receivable.principal(), note.id()));
        }
    }

    /** 원본이 아니라 취소한 청구를 가리키는 대체 청구를 만든다(R03-06). 회차와 채권은 그대로다. */
    @TlaAction({"R03.Reissue", "R04.AddCharge"})
    private void reissue(OperationContext context, ReceivableId id, InvoiceCorrection proposal) {
        Replacement replacement = proposal.replacement();
        ledger.extendDueDate(context, id, replacement.dueDate());
        var charge = new PricedCharge(replacement.total(), replacement.lines(),
                Map.of("source", "REISSUE", "replaces", proposal.invoiceId().toString()));
        Invoice invoice = billing.addReplacement(context, proposal.invoiceId(), replacement.dueDate(), charge, context.reason());
        if (charge.total().positive()) {
            ledger.post(context, id, NewMovement.ofInvoice(MovementKind.REISSUE_CHARGE, charge.total(), invoice.id()));
        }
    }

    Receivable receivableOf(InvoiceId id) {
        return receivables.findByCycle(invoices.invoice(id).cycleId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "청구의 채권을 찾을 수 없다"));
    }

    private Status status(InvoiceId id) {
        List<Invoice> documents = invoices.invoicesOf(invoices.invoice(id).cycleId());
        if (documents.stream().anyMatch(document -> id.equals(document.replacesId()))) {
            return Status.REPLACED;
        }
        if (documents.stream().anyMatch(document -> id.equals(document.voidsId()))) {
            return Status.VOIDED;
        }
        Invoice.Kind kind = invoices.invoice(id).kind();
        return kind == Invoice.Kind.ORIGINAL || kind == Invoice.Kind.REPLACEMENT ? Status.EFFECTIVE : Status.NOT_CORRECTABLE;
    }

    private static void requireValid(Replacement replacement, Receivable receivable) {
        if (replacement.lines() == null || replacement.lines().isEmpty()
                || !replacement.lines().stream().allMatch(InvoiceCorrectionAction::valid)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "대체 청구에는 올바른 산정 항목이 있어야 한다");
        }
        if (replacement.total().negative()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "대체 청구의 금액은 0원 이상이어야 한다");
        }
        if (replacement.dueDate() == null || replacement.dueDate().isBefore(receivable.dueDate())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST,
                    "대체 청구의 납부기한은 지금 기한보다 빠를 수 없다: " + receivable.dueDate());
        }
    }

    private static boolean valid(InvoiceLine line) {
        if (line == null || line.type() == null || line.amount() == null || line.description() == null
                || line.description().isBlank()) {
            return false;
        }
        boolean signed = switch (line.type()) {
            case PLAN_FEE, UPGRADE_DIFFERENCE -> !line.amount().negative();
            case PERCENT_DISCOUNT, FIXED_DISCOUNT -> !line.amount().positive();
            case ADJUSTMENT -> true;
        };
        boolean days = line.quantityDays() == null ? line.denominatorDays() == null
                : line.denominatorDays() != null && line.quantityDays() > 0 && line.denominatorDays() > 0;
        return signed && days;
    }
}
