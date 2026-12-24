package com.example.subscription.billing.application;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/** 다음 회차의 예정, 자동결제 예정일 변경, 회차와 산정 근거의 조회. */
@Service
public class CycleService {

    private final BillingRecords records;
    private final BillingCommandService commands;
    private final CycleCalculator calculator;
    private final Operations operations;
    private final SubscriptionQueries subscriptions;
    private final CatalogQueries catalog;
    private final ReceivableQueries receivables;
    private final ReceiptQueries receipts;
    private final CollectionSchedule schedule;

    CycleService(BillingRecords records, BillingCommandService commands, CycleCalculator calculator, Operations operations,
            SubscriptionQueries subscriptions, CatalogQueries catalog, ReceivableQueries receivables,
            ReceiptQueries receipts, CollectionSchedule schedule) {
        this.records = records;
        this.commands = commands;
        this.calculator = calculator;
        this.operations = operations;
        this.subscriptions = subscriptions;
        this.catalog = catalog;
        this.receivables = receivables;
        this.receipts = receipts;
        this.schedule = schedule;
    }

    /**
     * 구독의 회차(R02-01, R02-08). 확정한 것과 예정을 나눈다.
     *
     * @param upcoming 이용 중이 아니어서 다음 회차가 없으면 {@code null}
     */
    public record Overview(List<IssuedCycle> issued, UpcomingCycle upcoming) {
    }

    /**
     * 확정한 회차.
     *
     * @param dueDate  채권의 납부기한. 추가 청구로 늦춰졌으면 늦춘 날이다(Q33)
     * @param paidOn   실제 납부일. 채권에 남아 있는 충당마다 돈을 받은 날이고, 없으면 비어 있다
     * @param amount   모든 문서의 합
     */
    public record IssuedCycle(CycleId id, CyclePlan plan, LocalDate dueDate, List<LocalDate> paidOn, Money amount,
            List<Invoice> documents, long version) {
    }

    /**
     * 확정하기 전의 예정. 금액은 바뀔 수 있다.
     *
     * @param id            아직 저장하지 않았으면 {@code null}
     * @param pendingChange 시작일까지 적용할 예약 변경이 있어 날짜나 금액이 달라질 수 있는가
     */
    public record UpcomingCycle(CycleId id, CyclePlan plan, PricedCharge expected, boolean pendingChange, Long version) {
    }

    /** @param basis 산정에 쓴 값. 항목만 있는 문서면 {@code null} */
    public record InvoiceDetail(Invoice invoice, JsonNode basis) {
    }

    /** 다음 회차를 저장한다. 이미 있으면 지금 조건으로 날짜를 다시 계산한다. 회차 번호는 바뀌지 않는다(R03-01). */
    public BillingCycle planNext(SubscriptionId subscriptionId, String requestKey, Actor actor) {
        actor.requireAny(Role.SUBSCRIPTION_OPERATOR, Role.SYSTEM);
        var customer = subscriptions.get(subscriptionId).customerId();
        var command = new OperationCommand(OperationType.PLAN_CYCLE, requestKey, subscriptionId, actor, customer, null, null);
        return operations.execute(command, BillingCycle.class, context -> {
            Subscription subscription = subscriptions.get(subscriptionId);
            if (subscription.status() != SubscriptionStatus.ACTIVE) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이용 중인 구독만 다음 회차가 있다");
            }
            return commands.upsertPlanned(context, subscriptionId, nextPlan(subscription, nextTerm(subscription)));
        });
    }

    /**
     * 자동결제 예정일을 납부기한까지로 옮긴다(R02-03, Q35). 확정한 회차면 회수 일정도 같은 거래에서 옮긴다.
     *
     * @param expectedVersion 화면에서 본 회차의 버전. 그 사이에 바뀌었으면 거부한다
     */
    public BillingCycle moveCollectionDate(CycleId cycleId, LocalDate collectionDate, long expectedVersion, String reason,
            String requestKey, Actor actor) {
        actor.requireAny(Role.SUBSCRIPTION_OPERATOR);
        if (collectionDate == null || reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "예정일과 사유를 적어야 한다");
        }
        record Move(CycleId cycleId, LocalDate collectionDate, long expectedVersion) {
        }
        var customer = subscriptions.get(records.cycle(cycleId).subscriptionId()).customerId();
        var command = new OperationCommand(OperationType.MOVE_COLLECTION_DATE, requestKey,
                new Move(cycleId, collectionDate, expectedVersion), actor, customer, null, reason);
        return operations.execute(command, BillingCycle.class, context -> {
            BillingCycle cycle = records.cycle(cycleId);
            if (cycle.version() != expectedVersion) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT, "그 사이에 회차가 바뀌었다");
            }
            if (collectionDate.isBefore(context.today()) || collectionDate.isBefore(cycle.plan().billingDate())) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "예정일은 오늘이나 청구일보다 빠를 수 없다");
            }
            // 추가 청구로 늦춘 기한은 채권에만 있다(Q33).
            Receivable receivable = cycle.finalized() ? payable(cycleId) : null;
            LocalDate dueDate = receivable == null ? cycle.plan().dueDate() : receivable.dueDate();
            if (collectionDate.isAfter(dueDate)) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "예정일은 납부기한보다 늦을 수 없다: " + dueDate);
            }
            if (receivable != null) {
                schedule.moveTo(context, receivable.id(), collectionDate);
            }
            return commands.moveCollectionDate(context, cycle, collectionDate);
        });
    }

    private Receivable payable(CycleId cycleId) {
        return receivables.findByCycle(cycleId).filter(found -> found.balance().positive())
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_STATE, "결제할 금액이 없는 회차다"));
    }

    public Overview overview(SubscriptionId subscriptionId, Actor actor) {
        Subscription subscription = subscriptions.get(subscriptionId);
        actor.requireAccessTo(subscription.customerId());
        List<IssuedCycle> issued = records.cyclesOf(subscriptionId).stream().filter(BillingCycle::finalized)
                .map(this::issued).toList();
        return new Overview(issued, subscription.status() == SubscriptionStatus.ACTIVE ? upcoming(subscription) : null);
    }

    public InvoiceDetail invoice(InvoiceId id, Actor actor) {
        Invoice invoice = records.invoice(id);
        actor.requireAccessTo(subscriptions.get(records.cycle(invoice.cycleId()).subscriptionId()).customerId());
        return new InvoiceDetail(invoice, records.basis(id).orElse(null));
    }

    private IssuedCycle issued(BillingCycle cycle) {
        Optional<Receivable> receivable = receivables.findByCycle(cycle.id());
        List<LocalDate> paidOn = receivable.stream()
                .flatMap(found -> receipts.effectiveAllocationsOf(found.id()).stream())
                .map(allocation -> BusinessTime.dateOf(receipts.get(allocation.receiptId()).receivedAt()))
                .distinct().sorted().toList();
        List<Invoice> documents = records.invoicesOf(cycle.id());
        Money amount = documents.stream().map(Invoice::amount).reduce(Money.ZERO, Money::plus);
        return new IssuedCycle(cycle.id(), cycle.plan(), receivable.map(Receivable::dueDate).orElse(cycle.plan().dueDate()),
                paidOn, amount, documents, cycle.version());
    }

    private UpcomingCycle upcoming(Subscription subscription) {
        SubscriptionTerm term = nextTerm(subscription);
        CyclePlan plan = nextPlan(subscription, term);
        Optional<BillingCycle> saved = records.cycleByNumber(subscription.id(), plan.cycleNumber());
        // 저장된 날짜가 지금 조건과 같을 때만 저장된 것을 보인다. 옮긴 자동결제 예정일이 여기에 있다.
        CyclePlan shown = saved.map(BillingCycle::plan)
                .filter(stored -> stored.period().equals(plan.period())).orElse(plan);
        DiscountPolicy discount = term.discountPolicyId() == null ? null : catalog.discountPolicy(term.discountPolicyId());
        int ordinal = discount == null ? 0 : records.countDiscountedCycles(subscription.id(), term.discountPolicyId()) + 1;
        PricedCharge expected = calculator.price(catalog.planVersion(term.planVersionId()), discount, ordinal, shown);
        return new UpcomingCycle(saved.map(BillingCycle::id).orElse(null), shown, expected,
                subscriptions.hasUnappliedChange(subscription.id(), subscription.nextServiceStart()),
                saved.map(BillingCycle::version).orElse(null));
    }

    private SubscriptionTerm nextTerm(Subscription subscription) {
        return subscriptions.termOn(subscription.id(), subscription.nextServiceStart());
    }

    private CyclePlan nextPlan(Subscription subscription, SubscriptionTerm term) {
        return calculator.plan(subscription.nextCycleNumber(), subscription.nextServiceStart(), subscription.anchorDay(),
                catalog.billingPolicy(term.billingPolicyId()));
    }
}
