package com.example.subscription.finance.issuance;

import java.time.LocalDate;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingCommands.PlanChangeKind;
import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import com.example.subscription.subscription.application.port.SubscriptionCommands.AppliedUpgrade;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.stereotype.Service;

/** 요금제를 바로 올리고 남은 기간의 차액을 이번 회차에 추가 청구한다(Q12). 확정한 원본은 그대로 둔다. */
@Service
public class ImmediateUpgrade {

    /** 기한이 지나고 미수가 없는 채권에 추가 청구하면 며칠 뒤가 기한인가(Q12, Q33). 미리보기와 같은 값이다. */
    private static final int ADDITIONAL_CHARGE_DUE_DAYS = 7;

    private final Operations operations;
    private final SubscriptionQueries subscriptions;
    private final SubscriptionCommands subscriptionCommands;
    private final CatalogQueries catalog;
    private final CycleCalculator calculator;
    private final BillingQueries billing;
    private final BillingCommands billingCommands;
    private final ReceivableLedger ledger;
    private final ReceivableQueries receivables;
    private final CollectionSchedule schedule;

    ImmediateUpgrade(Operations operations, SubscriptionQueries subscriptions, SubscriptionCommands subscriptionCommands,
            CatalogQueries catalog, CycleCalculator calculator, BillingQueries billing, BillingCommands billingCommands,
            ReceivableLedger ledger, ReceivableQueries receivables, CollectionSchedule schedule) {
        this.operations = operations;
        this.subscriptions = subscriptions;
        this.subscriptionCommands = subscriptionCommands;
        this.catalog = catalog;
        this.calculator = calculator;
        this.billing = billing;
        this.billingCommands = billingCommands;
        this.ledger = ledger;
        this.receivables = receivables;
        this.schedule = schedule;
    }

    /**
     * 확인한 업그레이드의 요청.
     *
     * @param previewDigest 확인한 예상 결과의 digest. 지금 계산한 결과와 다르면 거부한다(Q30)
     * @param consentRef    고객의 동의나 고지의 증빙. 운영자가 처리할 때만 필요하다
     */
    public record UpgradeRequest(PlanVersionId planVersionId, String previewDigest, String consentRef) {
    }

    /**
     * 추가 청구의 결과.
     *
     * @param dueDate 추가 금액까지 합친 채권의 납부기한(Q33)
     */
    public record UpgradeCharge(ChangeId changeId, CycleId cycleId, InvoiceId invoiceId, ReceivableId receivableId,
            Money amount, LocalDate dueDate) {
    }

    @TlaAction("R02.Upgrade")
    public UpgradeCharge upgrade(SubscriptionId id, UpgradeRequest request, String reason, String requestKey, Actor actor) {
        CustomerId customer = subscriptions.get(id).customerId();
        actor.requireAny(Role.CUSTOMER, Role.SUBSCRIPTION_OPERATOR);
        actor.requireAccessTo(customer);
        record Upgrade(SubscriptionId subscriptionId, UpgradeRequest request) {
        }
        var command = new OperationCommand(OperationType.CHARGE_UPGRADE, requestKey, new Upgrade(id, request), actor,
                customer, null, reason);
        return operations.execute(command, UpgradeCharge.class, context -> {
            BillingCycle cycle = billing.finalizedCycleOn(id, context.today()).orElseThrow(() ->
                    new BusinessException(ErrorCode.INVALID_STATE, "이번 회차가 확정된 뒤에 바로 올릴 수 있다"));
            AppliedUpgrade applied = subscriptionCommands.applyUpgradeNow(context, id, request.planVersionId(),
                    request.previewDigest(), request.consentRef());
            return charge(context, cycle, applied);
        });
    }

    private UpgradeCharge charge(OperationContext context, BillingCycle cycle, AppliedUpgrade applied) {
        PricedCharge difference = difference(cycle, applied);
        Receivable before = receivables.findByCycle(cycle.id()).orElseThrow(() ->
                new BusinessException(ErrorCode.INVALID_STATE, "이번 회차의 채권이 없다"));
        // 미수가 남았으면 기한을 그대로 둔다. 늦추면 업그레이드로 연체가 풀린다(Q33).
        boolean extend = context.today().isAfter(before.dueDate()) && before.balance().zero();
        LocalDate dueDate = extend ? context.today().plusDays(ADDITIONAL_CHARGE_DUE_DAYS) : before.dueDate();
        if (extend) {
            ledger.extendDueDate(context, before.id(), dueDate);
        }

        Invoice invoice = billingCommands.addDebitNote(context, cycle.id(), dueDate, difference.lines(), context.reason());
        billingCommands.recordPlanChange(context, applied.changeId(), PlanChangeKind.ADD_CHARGE, difference.total(), invoice.id());
        boolean neverCharged = receivables.movements(before.id()).isEmpty();
        ledger.post(context, before.id(), NewMovement.ofInvoice(MovementKind.ADD_CHARGE, difference.total(), invoice.id()));
        if (neverCharged) {
            // 0원으로 확정한 회차라 회수 일정이 없다.
            schedule.open(context, before.id(), before.customerId(), applied.current().dunningPolicyId(), context.today());
        } else {
            schedule.reopen(context, before.id(), context.today());
        }
        context.publish(ReceivableEvents.of(EventType.RECEIVABLE_ADJUSTED, receivables.get(before.id()), difference.total(), invoice.id()));
        return new UpgradeCharge(applied.changeId(), cycle.id(), invoice.id(), before.id(), difference.total(), dueDate);
    }

    /** 할인은 이번 회차를 확정할 때와 같은 순번으로 계산한다. */
    private PricedCharge difference(BillingCycle cycle, AppliedUpgrade applied) {
        SubscriptionTerm previous = applied.previous();
        boolean discounted = previous.discountPolicyId() != null && cycle.discountOrdinal() != null;
        return calculator.upgradeDifference(catalog.planVersion(previous.planVersionId()),
                catalog.planVersion(applied.current().planVersionId()),
                discounted ? catalog.discountPolicy(previous.discountPolicyId()) : null,
                discounted ? cycle.discountOrdinal() : 1, cycle.plan(), applied.from());
    }
}
