package com.example.subscription.finance.issuance;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.ScheduledChanges;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** 시작한 회차를 확정하고 채권을 만든다. 밀린 회차는 오래된 것부터 하나씩 따라잡는다(R02-10). */
@Service
public class CycleIssuance {

    private static final Logger log = LoggerFactory.getLogger(CycleIssuance.class);
    private static final Actor WORKER = Actor.system("issuance");
    private static final int BATCH_SIZE = 100;

    private final Operations operations;
    private final SubscriptionQueries subscriptions;
    private final SubscriptionCommands subscriptionCommands;
    private final ScheduledChanges changes;
    private final CatalogQueries catalog;
    private final CycleCalculator calculator;
    private final BillingQueries billing;
    private final BillingCommands billingCommands;
    private final ReceivableLedger ledger;
    private final ReceivableQueries receivables;
    private final CollectionSchedule schedule;
    private final BusinessTime time;

    CycleIssuance(Operations operations, SubscriptionQueries subscriptions, SubscriptionCommands subscriptionCommands,
            ScheduledChanges changes, CatalogQueries catalog, CycleCalculator calculator, BillingQueries billing,
            BillingCommands billingCommands, ReceivableLedger ledger, ReceivableQueries receivables,
            CollectionSchedule schedule, BusinessTime time) {
        this.operations = operations;
        this.subscriptions = subscriptions;
        this.subscriptionCommands = subscriptionCommands;
        this.changes = changes;
        this.catalog = catalog;
        this.calculator = calculator;
        this.billing = billing;
        this.billingCommands = billingCommands;
        this.ledger = ledger;
        this.receivables = receivables;
        this.schedule = schedule;
        this.time = time;
    }

    /** 확정한 회차와 그 원본 청구, 채권. */
    record IssuedCycle(CycleId cycleId, InvoiceId invoiceId, ReceivableId receivableId, Money amount) {
    }

    /** 오늘까지 시작한 회차를 모두 확정하고, 이용 중이 아닌 구독의 해지도 적용한다. 여러 프로세스가 함께 돌려도 된다. */
    @Scheduled(fixedDelay = 5, timeUnit = TimeUnit.MINUTES)
    public void issueDue() {
        issueDue(BATCH_SIZE);
    }

    void issueDue(int batchSize) {
        changes.applyCancellationsWithoutBilling(batchSize);
        // 확정하지 못한 구독은 목록의 앞자리에 남는다. 그만큼 더 읽어야 뒤의 구독까지 간다.
        Set<SubscriptionId> stuck = new HashSet<>();
        while (true) {
            List<SubscriptionId> due = subscriptions.findDueForBilling(time.today(), batchSize + stuck.size()).stream()
                    .map(Subscription::id).filter(id -> !stuck.contains(id)).toList();
            if (due.isEmpty()) {
                return;
            }
            for (SubscriptionId id : due) {
                if (!catchUp(id)) {
                    stuck.add(id);
                }
            }
        }
    }

    /** @return 오늘까지의 회차를 모두 확정했으면 참. 한 구독의 실패는 다른 구독에 번지지 않는다 */
    private boolean catchUp(SubscriptionId id) {
        try {
            for (var next = nextToIssue(id); next.isPresent(); next = nextToIssue(id)) {
                issue(next.get());
            }
            return !due(subscriptions.get(id), time.today());
        } catch (RuntimeException e) {
            log.error("회차를 확정하지 못했다: {}", id, e);
            return false;
        }
    }

    /**
     * 예약 변경을 적용한 뒤 확정할 회차가 있으면 그 구독을 돌려준다(Q16). 변경은 그 회차의 시작일까지만 적용한다.
     * 오늘까지 적용하면 뒤 회차의 변경 때문에 밀린 회차를 확정하지 못한다.
     */
    @TlaAction("R03.Look")
    private Optional<Subscription> nextToIssue(SubscriptionId id) {
        LocalDate today = time.today();
        Subscription subscription = subscriptions.get(id);
        if (!due(subscription, today)) {
            return Optional.empty();
        }
        changes.applyDue(id, subscription.nextServiceStart());
        return Optional.of(subscriptions.get(id)).filter(applied -> issuable(applied, today));
    }

    /**
     * 회차 하나의 확정, 채권 발생, 회수 일정을 한 트랜잭션으로 저장한다. 같은 회차를 다시 요청하면 처음 결과를 돌려준다(R03-02).
     *
     * @param seen 확정하기로 판단할 때 읽은 구독. 고객 락을 잡은 뒤 다시 확인한다
     */
    @TlaAction({"R01.Invoice", "R02.Finalize", "R03.Issue"})
    IssuedCycle issue(Subscription seen) {
        SubscriptionId id = seen.id();
        int number = seen.nextCycleNumber();
        record Finalize(SubscriptionId subscriptionId, int cycleNumber) {
        }
        // 지급 의무는 회차가 시작될 때 생긴다(Q01). 늦게 확정해도 발생일은 시작일이다.
        var command = new OperationCommand(OperationType.FINALIZE_CYCLE, "finalize:" + id + ":" + number,
                new Finalize(id, number), WORKER, seen.customerId(), seen.nextServiceStart(), null);
        return operations.execute(command, IssuedCycle.class, context -> {
            Subscription subscription = subscriptions.get(id);
            context.requireCustomer(subscription.customerId());
            if (subscription.nextCycleNumber() != number || !subscription.nextServiceStart().equals(seen.nextServiceStart())
                    || !issuable(subscription, context.today())) {
                throw new BusinessException(ErrorCode.VERSION_CONFLICT, "그 사이에 구독이 바뀌어 회차를 확정할 수 없다: " + number);
            }
            return issue(context, subscription);
        });
    }

    private IssuedCycle issue(OperationContext context, Subscription subscription) {
        SubscriptionId id = subscription.id();
        SubscriptionTerm term = subscriptions.termOn(id, subscription.nextServiceStart());
        BillingPolicy policy = catalog.billingPolicy(term.billingPolicyId());
        CyclePlan plan = calculator.plan(subscription.nextCycleNumber(), subscription.nextServiceStart(),
                subscription.anchorDay(), policy);
        BillingCycle cycle = billingCommands.upsertPlanned(context, id, plan);

        DiscountPolicy discount = null;
        Integer ordinal = null;
        if (term.discountPolicyId() != null) {
            discount = catalog.discountPolicy(term.discountPolicyId());
            ordinal = billing.countDiscountedCycles(id, term.discountPolicyId()) + 1;
        }
        PricedCharge charge = calculator.price(catalog.planVersion(term.planVersionId()), discount,
                ordinal == null ? 0 : ordinal, cycle.plan());
        // 시작일이 아니라 확정한 날부터 센다(Q11). 제때 확정하면 둘은 같다.
        LocalDate dueDate = context.today().plusDays(policy.dueAfterDays());
        Invoice invoice = billingCommands.finalizeCycle(context, cycle.id(), term, ordinal, dueDate, charge);

        boolean zeroCharge = charge.total().zero();
        ReceivableId receivable = ledger.open(context, cycle.id(), id, subscription.customerId(), dueDate, zeroCharge);
        if (!zeroCharge) {
            ledger.post(context, receivable, NewMovement.ofInvoice(MovementKind.ORIGIN, charge.total(), invoice.id()));
            // 지난 자동결제 예정일은 확정하면서 오늘로 바뀐다.
            schedule.open(context, receivable, subscription.customerId(), term.dunningPolicyId(),
                    billing.cycle(cycle.id()).plan().collectionDate());
        }
        context.publish(ReceivableEvents.of(EventType.RECEIVABLE_OPENED, receivables.get(receivable), charge.total(), invoice.id()));
        subscriptionCommands.advanceCycle(context, id, plan.cycleNumber(), plan.period().end());
        return new IssuedCycle(cycle.id(), invoice.id(), receivable, charge.total());
    }

    /** 적용할 변경이 남았거나 보류됐으면 확정하지 않는다(Q16, Q32). */
    private boolean issuable(Subscription subscription, LocalDate today) {
        return due(subscription, today)
                && !subscriptions.hasUnappliedChange(subscription.id(), subscription.nextServiceStart());
    }

    private static boolean due(Subscription subscription, LocalDate today) {
        return subscription.status() == SubscriptionStatus.ACTIVE && !subscription.nextServiceStart().isAfter(today);
    }
}
