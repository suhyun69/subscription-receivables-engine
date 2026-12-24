package com.example.subscription.subscription.application;

import java.time.LocalDate;

import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.springframework.stereotype.Component;

/** 누가 무엇을 언제 바꿀 수 있는가. */
@Component
class ChangeRules {

    private final CatalogQueries catalog;
    private final SubscriptionStore subscriptions;
    private final ChangeStore changes;

    ChangeRules(CatalogQueries catalog, SubscriptionStore subscriptions, ChangeStore changes) {
        this.catalog = catalog;
        this.subscriptions = subscriptions;
        this.changes = changes;
    }

    /** 고객은 자기 구독만, 운영자는 모든 구독을 바꾼다. */
    static void requireMayChange(Actor actor, CustomerId owner) {
        if (actor.has(Role.SUBSCRIPTION_OPERATOR)) {
            return;
        }
        actor.requireAny(Role.CUSTOMER);
        if (!owner.equals(actor.customerId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "구독을 찾을 수 없다");
        }
    }

    static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
    }

    /** 고객이 직접 하지 않은 요금제 변경에는 동의나 고지의 증빙이 있어야 한다. */
    static void requireConsent(Actor actor, ChangeRequest request, String consentRef) {
        boolean byCustomer = !actor.has(Role.SUBSCRIPTION_OPERATOR);
        if (request.type() == ChangeType.PLAN && !byCustomer && (consentRef == null || consentRef.isBlank())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "고객의 동의나 고지의 증빙이 있어야 한다");
        }
    }

    /** 지금 상태와 이미 예약된 변경에 비추어 할 수 있는 변경인가. */
    void requirePossible(Subscription subscription, ChangeRequest request) {
        SubscriptionStatus status = subscription.status();
        boolean allowed = switch (request.type()) {
            case CANCEL -> status == SubscriptionStatus.ACTIVE || status == SubscriptionStatus.PAUSED
                    || status == SubscriptionStatus.SUSPENDED;
            case RESUME -> status == SubscriptionStatus.PAUSED;
            case PLAN, ANCHOR_DAY, PAUSE -> status == SubscriptionStatus.ACTIVE;
        };
        if (!allowed) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "지금 상태에서는 할 수 없는 변경이다: " + status);
        }
        for (ScheduledChange open : changes.findOpen(subscription.id())) {
            if (conflicts(open.request().type(), request)) {
                throw new BusinessException(ErrorCode.INVALID_STATE,
                        "먼저 예약한 변경을 취소해야 한다: " + open.request().type() + " " + open.id());
            }
        }
    }

    /** 같은 종류는 하나만 예약한다. 해지나 정지가 예약돼 있으면 그 뒤에 적용될 수 없는 변경은 받지 않는다. */
    private static boolean conflicts(ChangeType open, ChangeRequest request) {
        if (open == request.type()) {
            return true;
        }
        boolean stopping = open == ChangeType.CANCEL || open == ChangeType.PAUSE;
        return switch (request.type()) {
            case PLAN, ANCHOR_DAY -> stopping && request.timing() == ChangeTiming.NEXT_CYCLE;
            case PAUSE, RESUME -> open == ChangeType.CANCEL;
            case CANCEL -> false;
        };
    }

    /**
     * 적용하는 날에 고를 수 있는 요금제 버전인가. 고객은 그날 판매하는 버전만 고른다.
     * 운영자는 지금 요금제의 다른 버전이면 판매가 중지됐어도 적용할 수 있다.
     */
    void requireSelectable(Actor actor, Subscription subscription, ChangeRequest request, LocalDate effectiveDate) {
        if (request.type() != ChangeType.PLAN) {
            return;
        }
        PlanVersion target = catalog.planVersion(request.planVersionId());
        boolean selectable;
        if (actor.has(Role.SUBSCRIPTION_OPERATOR)) {
            var currentPlan = catalog.planVersion(subscriptions.latestTerm(subscription.id()).planVersionId()).planId();
            selectable = !target.effectiveFrom().isAfter(effectiveDate)
                    && (target.onSale() || target.planId().equals(currentPlan));
        } else {
            selectable = catalog.versionOnSale(target.planId(), effectiveDate).filter(target::equals).isPresent();
        }
        if (!selectable) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "적용하는 날에 고를 수 없는 요금제 버전이다");
        }
    }
}
