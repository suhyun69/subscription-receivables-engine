package com.example.subscription.subscription.application;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.ChangeService.ConfirmedChange;
import com.example.subscription.subscription.application.SubscriptionStore.SuspendedFor;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** 구독의 시작, 이용정지와 해제, 다른 모듈의 거래에 참여하는 변경. */
@Service
public class SubscriptionService implements SubscriptionCommands {

    private final Operations operations;
    private final CatalogQueries catalog;
    private final SubscriptionStore subscriptions;
    private final ChangeService changes;
    private final SubscriptionWriter writer;
    /** 이용정지를 직접 풀 때만 쓴다. 채권 모듈이 병합되기 전에는 빈이 없다. */
    private final ObjectProvider<ReceivableQueries> receivables;

    SubscriptionService(Operations operations, CatalogQueries catalog, SubscriptionStore subscriptions,
            ChangeService changes, SubscriptionWriter writer, ObjectProvider<ReceivableQueries> receivables) {
        this.operations = operations;
        this.catalog = catalog;
        this.subscriptions = subscriptions;
        this.changes = changes;
        this.writer = writer;
        this.receivables = receivables;
    }

    /** @param discountPolicyId 할인이 없으면 {@code null} */
    public record NewSubscription(CustomerId customerId, PlanVersionId planVersionId, PolicyVersionId billingPolicyId,
            PolicyVersionId discountPolicyId, PolicyVersionId dunningPolicyId) {
    }

    /**
     * 구독의 조건과 상태(R01-03).
     *
     * @param billingInterval 과금 주기. 월 정액만 지원한다
     * @param entitled        지금 이용할 수 있는가. 구독 상태와 따로 관리한다
     * @param changes         예약과 처리한 변경 전부
     */
    public record Details(Subscription subscription, String billingInterval, PlanVersion plan, SubscriptionTerm term,
            boolean entitled, List<ScheduledChange> changes) {
    }

    public Details details(SubscriptionId id, Actor actor) {
        Subscription subscription = subscriptions.get(id);
        actor.requireAccessTo(subscription.customerId());
        SubscriptionTerm term = subscriptions.latestTerm(id);
        return new Details(subscription, "MONTHLY", catalog.planVersion(term.planVersionId()), term,
                subscriptions.entitled(id), changes.changesOf(id, actor));
    }

    /** 오늘 구독을 시작한다. 판매 상태는 고를 때가 아니라 시작하는 거래 안에서 확인한다(R01-01). */
    @TlaAction("R01.Start")
    public Subscription start(NewSubscription request, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.SUBSCRIPTION_OPERATOR);
        if (request.customerId() == null || request.planVersionId() == null || request.billingPolicyId() == null
                || request.dunningPolicyId() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "고객, 요금제 버전, 청구 정책, 회수 정책이 있어야 한다");
        }
        var command = new OperationCommand(OperationType.START_SUBSCRIPTION, requestKey, request, actor,
                request.customerId(), null, reason);
        return operations.execute(command, Subscription.class, context -> {
            catalog.requireOnSale(context, request.planVersionId());
            LocalDate today = context.today();
            PlanVersion version = catalog.planVersion(request.planVersionId());
            if (catalog.versionOnSale(version.planId(), today).filter(version::equals).isEmpty()) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "오늘 신규 가입자에게 파는 버전이 아니다");
            }
            catalog.billingPolicy(request.billingPolicyId());
            catalog.dunningPolicy(request.dunningPolicyId());
            if (request.discountPolicyId() != null) {
                catalog.discountPolicy(request.discountPolicyId());
            }
            var subscription = new Subscription(SubscriptionId.newId(), request.customerId(), SubscriptionStatus.ACTIVE,
                    today, today.getDayOfMonth(), 1, today, 0);
            writer.start(context, subscription, new SubscriptionTerm(UUID.randomUUID(), request.planVersionId(),
                    request.billingPolicyId(), request.discountPolicyId(), request.dunningPolicyId(), today));
            return subscription;
        });
    }

    /** 운영자가 이용을 정지한다. 미수를 내도 저절로 풀리지 않는다. */
    @TlaAction("R01.Suspend")
    public Subscription suspend(SubscriptionId id, String reason, String requestKey, Actor actor) {
        return byOperator(OperationType.SUSPEND_SUBSCRIPTION, id, reason, requestKey, actor, (context, subscription) ->
                writer.suspend(context, subscription, SuspendedFor.OPERATOR));
    }

    /** 운영자가 이용정지를 푼다. 미수가 남아 있으면 풀 수 없다(Q07). */
    @TlaAction({"R01.Restore", "R04.ChangeSub"})
    public Subscription restore(SubscriptionId id, String reason, String requestKey, Actor actor) {
        return byOperator(OperationType.RESTORE_SUBSCRIPTION, id, reason, requestKey, actor, (context, subscription) -> {
            if (subscription.status() != SubscriptionStatus.SUSPENDED) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이용정지된 구독이 아니다: " + subscription.status());
            }
            if (receivables.getObject().outstandingTotal(id).positive()) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "미수가 남아 있어 이용정지를 풀 수 없다");
            }
            writer.restart(context, subscription, "SUBSCRIPTION_RESTORED");
        });
    }

    @Override
    public void advanceCycle(OperationContext context, SubscriptionId id, int finalizedCycleNumber, LocalDate nextServiceStart) {
        subscriptions.getLocked(context, id);
        subscriptions.advance(id, finalizedCycleNumber, nextServiceStart);
    }

    /** 거래의 처리자가 그 구독의 고객이거나 구독 운영자여야 하고, 거래에 사유가 있어야 한다. */
    @Override
    public AppliedUpgrade applyUpgradeNow(OperationContext context, SubscriptionId id, PlanVersionId target,
            String previewDigest, String consentRef) {
        var request = new ChangeRequest(ChangeType.PLAN, ChangeTiming.IMMEDIATE, target, null);
        ScheduledChange change = changes.confirmUpgradeNow(context, id,
                new ConfirmedChange(request, previewDigest, context.reason(), consentRef));
        SubscriptionTerm previous = subscriptions.latestTerm(id);
        SubscriptionTerm current = writer.changePlan(context, subscriptions.get(id), change, change.effectiveDate());
        return new AppliedUpgrade(change.id(), previous, current, change.effectiveDate());
    }

    @Override
    @TlaAction({"R01.Suspend", "R04.ChangeSub"})
    public void suspendForArrears(OperationContext context, SubscriptionId id) {
        Subscription subscription = subscriptions.getLocked(context, id);
        if (subscription.status() == SubscriptionStatus.ACTIVE) {
            writer.suspend(context, subscription, SuspendedFor.ARREARS);
        }
    }

    @Override
    @TlaAction({"R01.Restore", "R04.ChangeSub"})
    public void restoreAfterArrears(OperationContext context, SubscriptionId id) {
        Subscription subscription = subscriptions.getLocked(context, id);
        if (subscriptions.suspendedFor(id) == SuspendedFor.ARREARS) {
            writer.restart(context, subscription, "SUBSCRIPTION_RESTORED");
        }
    }

    private interface Change {
        void apply(OperationContext context, Subscription subscription);
    }

    private Subscription byOperator(OperationType type, SubscriptionId id, String reason, String requestKey, Actor actor,
            Change change) {
        actor.requireAny(Role.SUBSCRIPTION_OPERATOR);
        ChangeRules.requireReason(reason);
        record Target(SubscriptionId subscriptionId) {
        }
        var command = new OperationCommand(type, requestKey, new Target(id), actor, subscriptions.get(id).customerId(), null, reason);
        return operations.execute(command, Subscription.class, context -> {
            change.apply(context, subscriptions.getLocked(context, id));
            return subscriptions.get(id);
        });
    }
}
