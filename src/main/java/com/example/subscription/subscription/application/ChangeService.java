package com.example.subscription.subscription.application;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingCommands.PlanChangeKind;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.OperationWork;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.subscription.application.port.ScheduledChanges;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 구독 변경의 미리보기, 예약, 취소, 적용(R01-04, R01-06). */
@Service
public class ChangeService implements ScheduledChanges {

    private static final Logger log = LoggerFactory.getLogger(ChangeService.class);
    private static final Actor WORKER = Actor.system("subscription");

    private final Operations operations;
    private final SubscriptionStore subscriptions;
    private final ChangeStore changes;
    private final ChangePreviewer previewer;
    private final ChangeRules rules;
    private final SubscriptionWriter writer;
    private final BillingCommands billing;
    private final BusinessTime time;

    ChangeService(Operations operations, SubscriptionStore subscriptions, ChangeStore changes, ChangePreviewer previewer,
            ChangeRules rules, SubscriptionWriter writer, BillingCommands billing, BusinessTime time) {
        this.operations = operations;
        this.subscriptions = subscriptions;
        this.changes = changes;
        this.previewer = previewer;
        this.rules = rules;
        this.writer = writer;
        this.billing = billing;
        this.time = time;
    }

    /**
     * 확인한 변경의 요청.
     *
     * @param previewDigest 확인한 예상 결과의 {@link ConfirmablePreview#digest}
     * @param consentRef    고객의 동의나 고지의 증빙. 운영자가 요금제를 바꿀 때만 필요하다
     */
    public record ConfirmedChange(ChangeRequest request, String previewDigest, String reason, String consentRef) {
    }

    /** 즉시 업그레이드의 추가 청구액과 납부기한도 여기서 확인한다(Q33). */
    public ConfirmablePreview preview(SubscriptionId id, ChangeRequest request, Actor actor) {
        Subscription subscription = subscriptions.get(id);
        ChangeRules.requireMayChange(actor, subscription.customerId());
        return check(subscription, request, time.today(), actor);
    }

    /** 다음 회차부터 적용할 변경을 예약한다. 확인한 결과와 지금 계산한 결과가 다르면 거부한다. */
    @TlaAction("R01.Schedule")
    public ScheduledChange schedule(SubscriptionId id, ConfirmedChange change, String requestKey, Actor actor) {
        if (change.request().timing() != ChangeTiming.NEXT_CYCLE) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "즉시 적용하는 변경은 예약할 수 없다");
        }
        return execute(OperationType.SCHEDULE_CHANGE, id, change, requestKey, actor, context -> {
            ConfirmablePreview confirmed = confirm(context, id, change);
            var scheduled = toChange(context, id, change, confirmed, ChangeStatus.SCHEDULED);
            changes.insert(context, scheduled);
            audit(context, "CHANGE_SCHEDULED", null, scheduled);
            return scheduled;
        });
    }

    /** 일시정지를 바로 푼다. 재개한 날이 새 청구 기준일이다(Q14). */
    @TlaAction("R01.Restore")
    public ScheduledChange resume(SubscriptionId id, ConfirmedChange change, String requestKey, Actor actor) {
        if (change.request().type() != ChangeType.RESUME) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "재개가 아니다");
        }
        return execute(OperationType.RESTORE_SUBSCRIPTION, id, change, requestKey, actor, context -> {
            ConfirmablePreview confirmed = confirm(context, id, change);
            var applied = toChange(context, id, change, confirmed, ChangeStatus.APPLIED);
            changes.insert(context, applied);
            writer.restart(context, subscriptions.get(id), "SUBSCRIPTION_RESUMED");
            return applied;
        });
    }

    /**
     * 적용하기 전의 변경을 취소한다. 보류된 변경은 취소하면 처리된 것이고, 밀린 회차는 바뀌기 전 조건으로 확정된다(Q32).
     * 고객은 자기가 요청한 변경만 취소한다.
     */
    @TlaAction("R01.Withdraw")
    public ScheduledChange withdraw(SubscriptionId id, ChangeId changeId, String reason, String requestKey, Actor actor) {
        ChangeRules.requireReason(reason);
        record Withdraw(ChangeId changeId) {
        }
        Subscription subscription = subscriptions.get(id);
        ChangeRules.requireMayChange(actor, subscription.customerId());
        var command = new OperationCommand(OperationType.WITHDRAW_CHANGE, requestKey, new Withdraw(changeId), actor,
                subscription.customerId(), null, reason);
        return operations.execute(command, ScheduledChange.class, context -> {
            ScheduledChange before = changeOf(id, changeId);
            if (!actor.has(Role.SUBSCRIPTION_OPERATOR) && !before.requestedBy().equals(actor.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "직접 요청한 변경만 취소할 수 있다");
            }
            changes.markWithdrawn(changeId);
            ScheduledChange after = changes.get(changeId);
            audit(context, "CHANGE_WITHDRAWN", before, after);
            return after;
        });
    }

    /** 보류된 변경을 지금 적용하면 어떻게 되는가. 고객에게 다시 확인받을 내용이다(Q36). */
    public ConfirmablePreview previewHeld(SubscriptionId id, ChangeId changeId, Actor actor) {
        Subscription subscription = subscriptions.get(id);
        ChangeRules.requireMayChange(actor, subscription.customerId());
        return checkHeld(subscription, changeId);
    }

    /**
     * 보류된 변경의 새 예상 결과를 다시 확인받고 바로 적용한다(Q36). 적용일은 원래대로라서 밀린 회차부터 바뀐 조건으로
     * 확정된다. 확인받은 뒤 적용하기 전에 결과가 또 달라지면 다시 보류된 채로 돌려준다.
     *
     * @param consentRef 고객이 다시 확인한 증빙. 운영자가 요금제 변경을 처리할 때는 꼭 있어야 한다
     */
    public ScheduledChange reconfirm(SubscriptionId id, ChangeId changeId, String previewDigest, String reason,
            String consentRef, String requestKey, Actor actor) {
        confirmAgain(id, changeId, previewDigest, reason, consentRef, requestKey, actor);
        // 여기서 멈춰도 다시 예약된 상태라서 회차를 확정하는 작업이 적용한다.
        applyDue(id, time.today());
        return changes.get(changeId);
    }

    @TlaAction("R01.Reconfirm")
    private void confirmAgain(SubscriptionId id, ChangeId changeId, String previewDigest, String reason, String consentRef,
            String requestKey, Actor actor) {
        Subscription subscription = subscriptions.get(id);
        ChangeRules.requireMayChange(actor, subscription.customerId());
        ChangeRules.requireReason(reason);
        record Reconfirm(ChangeId changeId, String previewDigest, String consentRef) {
        }
        var command = new OperationCommand(OperationType.RECONFIRM_CHANGE, requestKey,
                new Reconfirm(changeId, previewDigest, consentRef), actor, subscription.customerId(), null, reason);
        operations.execute(command, ScheduledChange.class, context -> {
            ConfirmablePreview now = checkHeld(subscriptions.getLocked(context, id), changeId);
            ScheduledChange before = changes.get(changeId);
            ChangeRules.requireConsent(actor, before.request(), consentRef);
            requireSame(now, previewDigest);
            changes.markReconfirmed(changeId, now, consentRef);
            ScheduledChange after = changes.get(changeId);
            audit(context, "CHANGE_RECONFIRMED", before, after);
            return after;
        });
    }

    private ConfirmablePreview checkHeld(Subscription subscription, ChangeId changeId) {
        ScheduledChange held = changeOf(subscription.id(), changeId);
        if (held.status() != ChangeStatus.HELD) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "보류된 변경이 아니다: " + held.status());
        }
        if (subscription.status() != SubscriptionStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이용 중인 구독이 아니라서 적용할 수 없다: " + subscription.status());
        }
        return previewer.forHeld(subscription, held);
    }

    private ScheduledChange changeOf(SubscriptionId id, ChangeId changeId) {
        ScheduledChange change = changes.get(changeId);
        if (!change.subscriptionId().equals(id)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "예약 변경을 찾을 수 없다");
        }
        return change;
    }

    @Override
    public void applyDue(SubscriptionId id, LocalDate date) {
        LocalDate today = time.today();
        LocalDate through = date.isAfter(today) ? today : date;
        Optional<ScheduledChange> due = changes.nextDue(subscriptions.get(id), through);
        while (due.isPresent()) {
            ScheduledChange change = due.get();
            try {
                if (apply(change).status() == ChangeStatus.HELD) {
                    return;
                }
            } catch (BusinessException e) {
                // 읽은 뒤에 취소됐거나 다른 처리가 먼저 적용했으면 다음 변경으로 넘어간다.
                if (changes.get(change.id()).status() == ChangeStatus.SCHEDULED) {
                    throw e;
                }
            }
            due = changes.nextDue(subscriptions.get(id), through);
        }
    }

    @Override
    public void applyCancellationsWithoutBilling(int limit) {
        LocalDate today = time.today();
        for (SubscriptionId id : changes.findCancellationsWithoutBilling(today, limit)) {
            try {
                applyDue(id, today);
            } catch (RuntimeException e) {
                log.error("해지를 적용하지 못했다: {}", id, e);
            }
        }
    }

    public List<ScheduledChange> changesOf(SubscriptionId id, Actor actor) {
        actor.requireAccessTo(subscriptions.get(id).customerId());
        return changes.findBySubscription(id);
    }

    /** 담당자가 처리할 변경(Q30, Q32). */
    public List<ScheduledChange> held(int limit, Actor actor) {
        actor.requireAny(Role.SUBSCRIPTION_OPERATOR, Role.SUPPORT_READONLY);
        return changes.findHeld(limit);
    }

    /** 고객 락을 잡은 뒤에 취소됐는지와 예상 결과가 그대로인지 다시 본다. */
    @TlaAction({"R01.Apply", "R02.ChangeAnchor", "R02.Downgrade", "R04.ChangeSub"})
    private ScheduledChange apply(ScheduledChange due) {
        record Apply(ChangeId changeId) {
        }
        // 두 번 적용하는 것은 락을 잡고 보는 상태가 막는다. 예약마다 정한 번호를 쓰면 보류됐던 결과가 되풀이된다.
        var command = new OperationCommand(OperationType.APPLY_CHANGE, "apply-change:" + UUID.randomUUID(), new Apply(due.id()), WORKER,
                subscriptions.get(due.subscriptionId()).customerId(), null, due.reason());
        return operations.execute(command, ScheduledChange.class, context -> {
            Subscription subscription = subscriptions.getLocked(context, due.subscriptionId());
            ScheduledChange change = changes.get(due.id());
            if (change.status() != ChangeStatus.SCHEDULED) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이미 적용했거나 취소한 예약 변경이다");
            }
            ChangeType type = change.request().type();
            if (type != ChangeType.CANCEL && subscription.status() != SubscriptionStatus.ACTIVE) {
                return hold(context, change, "이용 중인 구독이 아니다: " + subscription.status());
            }
            switch (type) {
                case CANCEL -> writer.cancel(context, subscription, change.effectiveDate());
                case PAUSE -> writer.pause(context, subscription, change.effectiveDate());
                case PLAN, ANCHOR_DAY -> {
                    ConfirmablePreview now;
                    try {
                        now = previewer.forApplication(subscription, change.request());
                    } catch (BusinessException e) {
                        return hold(context, change, "예상 결과를 계산할 수 없다: " + e.getMessage());
                    }
                    if (!now.digest().equals(change.previewDigest())) {
                        return hold(context, change, "확인한 예상 결과와 달라졌다. 지금 계산한 결과: " + summary(now.preview()));
                    }
                    if (type == ChangeType.PLAN) {
                        changePlan(context, subscription, change, now.preview());
                    } else {
                        writer.changeAnchor(context, subscription, change.request().anchorDay(), now.preview().effectiveDate());
                    }
                }
                case RESUME -> throw new IllegalStateException("재개는 예약하지 않는다: " + change.id());
            }
            changes.markApplied(context, change.id());
            ScheduledChange applied = changes.get(change.id());
            audit(context, "CHANGE_APPLIED", change, applied);
            return applied;
        });
    }

    /** 달라지는 금액은 다음 회차에 반영한 것으로 한 번 기록한다(R02-05). */
    private void changePlan(OperationContext context, Subscription subscription, ScheduledChange change, ChangePreview now) {
        Money difference = now.amount().minus(previewer.amountBefore(subscription, now));
        writer.changePlan(context, subscription, change, now.effectiveDate());
        billing.recordPlanChange(context, change.id(), PlanChangeKind.NEXT_CYCLE, difference, null);
    }

    /** 예외를 던지면 저장되지 않으므로 결과로 알린다. */
    private ScheduledChange hold(OperationContext context, ScheduledChange change, String reason) {
        changes.markHeld(change.id(), reason);
        ScheduledChange held = changes.get(change.id());
        audit(context, "CHANGE_HELD", change, held);
        context.publish(new DomainEvent(EventType.CHANGE_HELD, change.subscriptionId().value(),
                Map.of("changeId", change.id().value(), "type", change.request().type(), "effectiveDate", change.effectiveDate())));
        return held;
    }

    private static String summary(ChangePreview preview) {
        return preview.effectiveDate() + "부터 " + preview.cycle().period().end() + " 전까지 " + preview.amount().amount() + "원";
    }

    private ConfirmablePreview confirm(OperationContext context, SubscriptionId id, ConfirmedChange change) {
        ConfirmablePreview now = check(subscriptions.getLocked(context, id), change.request(), context.today(), context.actor());
        requireSame(now, change.previewDigest());
        return now;
    }

    private ConfirmablePreview check(Subscription subscription, ChangeRequest request, LocalDate today, Actor actor) {
        rules.requirePossible(subscription, request);
        ConfirmablePreview preview = previewer.forRequest(subscription, request, today);
        rules.requireSelectable(actor, subscription, request, preview.preview().effectiveDate());
        return preview;
    }

    /** 즉시 업그레이드. 추가 청구를 하는 쪽의 거래에 참여한다. */
    ScheduledChange confirmUpgradeNow(OperationContext context, SubscriptionId id, ConfirmedChange change) {
        requireComplete(change, subscriptions.get(id), context.actor());
        ConfirmablePreview confirmed = confirm(context, id, change);
        var applied = toChange(context, id, change, confirmed, ChangeStatus.APPLIED);
        changes.insert(context, applied);
        return applied;
    }

    private ScheduledChange execute(OperationType type, SubscriptionId id, ConfirmedChange change, String requestKey,
            Actor actor, OperationWork<ScheduledChange> work) {
        Subscription subscription = subscriptions.get(id);
        requireComplete(change, subscription, actor);
        record Change(SubscriptionId subscriptionId, ConfirmedChange change) {
        }
        return operations.execute(new OperationCommand(type, requestKey, new Change(id, change), actor,
                subscription.customerId(), null, change.reason()), ScheduledChange.class, work);
    }

    private static void requireComplete(ConfirmedChange change, Subscription subscription, Actor actor) {
        ChangeRules.requireMayChange(actor, subscription.customerId());
        ChangeRules.requireReason(change.reason());
        ChangeRules.requireConsent(actor, change.request(), change.consentRef());
    }

    private static void requireSame(ConfirmablePreview now, String confirmedDigest) {
        if (!now.digest().equals(confirmedDigest)) {
            throw new BusinessException(ErrorCode.PREVIEW_STALE, "확인한 예상 결과와 달라졌다. 다시 확인해야 한다");
        }
    }

    private static ScheduledChange toChange(OperationContext context, SubscriptionId id, ConfirmedChange change,
            ConfirmablePreview confirmed, ChangeStatus status) {
        boolean applied = status == ChangeStatus.APPLIED;
        return new ScheduledChange(ChangeId.newId(), id, change.request(), confirmed.preview().effectiveDate(), status,
                confirmed.preview(), confirmed.digest(), change.reason(), context.actor().id(), change.consentRef(), null,
                applied ? context.id() : null, applied ? context.recordedAt() : null, context.recordedAt());
    }

    private static void audit(OperationContext context, String action, ScheduledChange before, ScheduledChange after) {
        context.audit(new AuditEntry(action, "ScheduledChange", after.id().value(), before, after, after.effectiveDate()));
    }
}
