package com.example.subscription.subscription.application;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.subscription.application.SubscriptionStore.SuspendedFor;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.stereotype.Component;

/** 구독을 바꾸고 변경 전후의 조건을 남긴다(R01-05, R01-08). 채권은 건드리지 않는다(R04-06). */
@Component
class SubscriptionWriter {

    /** 허용된 전이. 해지된 구독은 어디로도 가지 않는다. */
    private static final Map<SubscriptionStatus, Set<SubscriptionStatus>> ALLOWED = Map.of(
            SubscriptionStatus.PENDING, Set.of(SubscriptionStatus.ACTIVE, SubscriptionStatus.CANCELLED),
            SubscriptionStatus.ACTIVE, Set.of(SubscriptionStatus.PAUSED, SubscriptionStatus.SUSPENDED, SubscriptionStatus.CANCELLED),
            SubscriptionStatus.PAUSED, Set.of(SubscriptionStatus.ACTIVE, SubscriptionStatus.CANCELLED),
            SubscriptionStatus.SUSPENDED, Set.of(SubscriptionStatus.ACTIVE, SubscriptionStatus.CANCELLED),
            SubscriptionStatus.CANCELLED, Set.of());

    private final SubscriptionStore subscriptions;
    private final ChangeStore changes;

    SubscriptionWriter(SubscriptionStore subscriptions, ChangeStore changes) {
        this.subscriptions = subscriptions;
        this.changes = changes;
    }

    /** 변경 이력에 남기는 조건. */
    @TlaVariable({"R01.sub", "R04.sub"})
    record State(Subscription subscription, SuspendedFor suspendedFor, SubscriptionTerm term) {
    }

    State state(SubscriptionId id) {
        return new State(subscriptions.get(id), subscriptions.suspendedFor(id), subscriptions.latestTerm(id));
    }

    void pause(OperationContext context, Subscription subscription, LocalDate from) {
        stop(context, subscription, SubscriptionStatus.PAUSED, null, from, "SUBSCRIPTION_PAUSED", EventType.SUBSCRIPTION_CHANGED);
    }

    void cancel(OperationContext context, Subscription subscription, LocalDate from) {
        stop(context, subscription, SubscriptionStatus.CANCELLED, null, from, "SUBSCRIPTION_CANCELLED", EventType.SUBSCRIPTION_CHANGED);
    }

    void suspend(OperationContext context, Subscription subscription, SuspendedFor cause) {
        stop(context, subscription, SubscriptionStatus.SUSPENDED, cause, context.today(), "SUBSCRIPTION_SUSPENDED",
                EventType.SUBSCRIPTION_SUSPENDED);
    }

    /**
     * 이용을 다시 시작한다. 오늘이 새 청구 기준일이다(Q14, Q07). 해지가 예약돼 있으면 해지일 전에는
     * 새 회차를 시작하지 않는다. 시작하면 곧 해지할 고객에게 한 달치를 청구한다.
     */
    void restart(OperationContext context, Subscription subscription, String action) {
        requireAllowed(subscription, SubscriptionStatus.ACTIVE);
        State before = state(subscription.id());
        LocalDate next = changes.findOpen(subscription.id()).stream()
                .filter(change -> change.request().type() == ChangeType.CANCEL).map(ScheduledChange::effectiveDate)
                .reduce(ChangePreviewer.restartDate(subscription, context.today()), (a, b) -> a.isAfter(b) ? a : b);
        subscriptions.update(subscription, SubscriptionStatus.ACTIVE, null, context.today().getDayOfMonth(), next);
        entitle(context, subscription.id(), true, context.today(), action);
        record(context, action, before, context.today(), EventType.SUBSCRIPTION_CHANGED);
    }

    void changeAnchor(OperationContext context, Subscription subscription, int anchorDay, LocalDate from) {
        State before = state(subscription.id());
        subscriptions.update(subscription, subscription.status(), before.suspendedFor(), anchorDay, subscription.nextServiceStart());
        record(context, "ANCHOR_DAY_CHANGED", before, from, EventType.SUBSCRIPTION_CHANGED);
    }

    /** 요금제만 바꾸고 정책은 그대로 둔다. 새 조건을 돌려준다. */
    SubscriptionTerm changePlan(OperationContext context, Subscription subscription, ScheduledChange change, LocalDate from) {
        State before = state(subscription.id());
        SubscriptionTerm old = before.term();
        var term = new SubscriptionTerm(UUID.randomUUID(), change.request().planVersionId(), old.billingPolicyId(),
                old.discountPolicyId(), old.dunningPolicyId(), from);
        subscriptions.addTerm(context, subscription.id(), term, change.id());
        record(context, "PLAN_CHANGED", before, from, EventType.SUBSCRIPTION_CHANGED);
        return term;
    }

    void start(OperationContext context, Subscription subscription, SubscriptionTerm term) {
        subscriptions.insert(context, subscription);
        subscriptions.addTerm(context, subscription.id(), term, null);
        entitle(context, subscription.id(), true, subscription.joinedOn(), "SUBSCRIPTION_STARTED");
        context.audit(new AuditEntry("SUBSCRIPTION_STARTED", "Subscription", subscription.id().value(), null,
                state(subscription.id()), subscription.joinedOn()));
        publish(context, EventType.SUBSCRIPTION_CHANGED, subscription.id(), "SUBSCRIPTION_STARTED", subscription.joinedOn());
    }

    private void stop(OperationContext context, Subscription subscription, SubscriptionStatus to, SuspendedFor cause,
            LocalDate from, String action, EventType event) {
        requireAllowed(subscription, to);
        State before = state(subscription.id());
        subscriptions.update(subscription, to, cause, subscription.anchorDay(), subscription.nextServiceStart());
        if (subscriptions.entitled(subscription.id())) {
            entitle(context, subscription.id(), false, from, action);
        }
        record(context, action, before, from, event);
    }

    private static void requireAllowed(Subscription subscription, SubscriptionStatus to) {
        if (!ALLOWED.get(subscription.status()).contains(to)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "바꿀 수 없는 상태다: " + subscription.status() + " -> " + to);
        }
    }

    private void entitle(OperationContext context, SubscriptionId id, boolean allowed, LocalDate from, String reason) {
        subscriptions.addEntitlement(context, id, allowed, from, reason);
        context.publish(new DomainEvent(EventType.ENTITLEMENT_CHANGED, id.value(),
                Map.of("allowed", allowed, "effectiveFrom", from)));
    }

    private void record(OperationContext context, String action, State before, LocalDate effectiveDate, EventType event) {
        SubscriptionId id = before.subscription().id();
        context.audit(new AuditEntry(action, "Subscription", id.value(), before, state(id), effectiveDate));
        publish(context, event, id, action, effectiveDate);
    }

    private void publish(OperationContext context, EventType event, SubscriptionId id, String action, LocalDate effectiveDate) {
        context.publish(new DomainEvent(event, id.value(), Map.of("change", action, "effectiveDate", effectiveDate,
                "status", subscriptions.get(id).status())));
    }
}
