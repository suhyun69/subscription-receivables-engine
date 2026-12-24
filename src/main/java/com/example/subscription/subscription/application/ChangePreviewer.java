package com.example.subscription.subscription.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Predicate;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.ChangePreview.Conditions;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** 변경의 예상 결과를 계산한다(R01-06). 저장된 값을 바꾸지 않는다. */
@Component
class ChangePreviewer {

    /** 납부기한이 지나고 미수가 없는 채권에 추가 청구하면 추가 청구일에서 며칠 뒤가 기한인가(Q12, Q33). */
    static final int ADDITIONAL_CHARGE_DUE_DAYS = 7;

    private final CycleCalculator calculator;
    private final BillingQueries billing;
    private final CatalogQueries catalog;
    private final SubscriptionStore subscriptions;
    private final ChangeStore changes;
    private final ReceivableQueries receivables;
    private final JsonMapper json;

    ChangePreviewer(CycleCalculator calculator, BillingQueries billing, CatalogQueries catalog,
            SubscriptionStore subscriptions, ChangeStore changes, ReceivableQueries receivables, JsonMapper json) {
        this.calculator = calculator;
        this.billing = billing;
        this.catalog = catalog;
        this.subscriptions = subscriptions;
        this.changes = changes;
        this.receivables = receivables;
        this.json = json;
    }

    /** 다음에 확정할 회차와 그때의 조건. */
    private record NextCycle(int number, LocalDate start, int anchorDay, PlanVersionId plan) {
    }

    /** 오늘 요청하면 어떻게 되는가. */
    ConfirmablePreview forRequest(Subscription subscription, ChangeRequest request, LocalDate today) {
        SubscriptionTerm term = subscriptions.latestTerm(subscription.id());
        return confirmable(switch (request.type()) {
            case PLAN -> request.timing() == ChangeTiming.IMMEDIATE
                    ? upgradeNow(subscription, request, today)
                    : nextCycle(subscription, term, request, project(subscription, term, start -> start.isAfter(today)));
            // 다음 미확정 회차부터 적용한다(Q13). 아직 확정한 회차가 없으면 첫 회차 다음부터다.
            case ANCHOR_DAY -> nextCycle(subscription, term, request,
                    project(subscription, term, start -> start.isAfter(subscription.joinedOn())));
            case PAUSE, CANCEL -> stop(subscription, term, request, stopDate(subscription, term, today));
            case RESUME -> cycle(subscription, term, request,
                    new NextCycle(subscription.nextCycleNumber(), restartDate(subscription, today), today.getDayOfMonth(),
                            term.planVersionId()));
        });
    }

    /** 예약한 요금제나 기준일 변경을 지금 적용하면 어떻게 되는가. 앞선 변경은 이미 적용됐다. */
    ConfirmablePreview forApplication(Subscription subscription, ChangeRequest request) {
        SubscriptionTerm term = subscriptions.latestTerm(subscription.id());
        return confirmable(nextCycle(subscription, term, request, new NextCycle(subscription.nextCycleNumber(),
                subscription.nextServiceStart(), subscription.anchorDay(), term.planVersionId())));
    }

    /** 보류된 변경을 다시 확인받으면 어떻게 되는가(Q36). 적용할 때와 같은 방법으로 계산한다. */
    ConfirmablePreview forHeld(Subscription subscription, ScheduledChange held) {
        if (held.request().type() == ChangeType.PAUSE) {
            return confirmable(stop(subscription, subscriptions.latestTerm(subscription.id()), held.request(), held.effectiveDate()));
        }
        return forApplication(subscription, held.request());
    }

    /** 같은 회차를 바꾸기 전 요금제로 청구했을 금액. */
    Money amountBefore(Subscription subscription, ChangePreview preview) {
        SubscriptionTerm term = subscriptions.latestTerm(subscription.id());
        return price(subscription, term, preview.before().planVersionId(), preview.cycle()).total();
    }

    /**
     * 청구를 다시 시작하는 날(Q14, Q07). 이미 확정한 회차가 남아 있으면 그 회차가 끝난 뒤부터다.
     * 그렇지 않으면 같은 기간을 두 번 청구한다(R03-01).
     */
    static LocalDate restartDate(Subscription subscription, LocalDate today) {
        return subscription.nextServiceStart().isAfter(today) ? subscription.nextServiceStart() : today;
    }

    private NextCycle project(Subscription subscription, SubscriptionTerm term, Predicate<LocalDate> found) {
        var scheduled = changes.findOpen(subscription.id()).stream()
                .filter(change -> change.status() == ChangeStatus.SCHEDULED).toList();
        var policy = catalog.billingPolicy(term.billingPolicyId());
        var next = new NextCycle(subscription.nextCycleNumber(), subscription.nextServiceStart(), subscription.anchorDay(),
                term.planVersionId());
        while (true) {
            next = withScheduled(next, scheduled);
            if (found.test(next.start())) {
                return next;
            }
            LocalDate end = calculator.plan(next.number(), next.start(), next.anchorDay(), policy).period().end();
            next = new NextCycle(next.number() + 1, end, next.anchorDay(), next.plan());
        }
    }

    /** 먼저 예약한 요금제와 기준일 변경은 이 변경보다 먼저 적용된다. */
    private static NextCycle withScheduled(NextCycle next, List<ScheduledChange> scheduled) {
        int anchorDay = next.anchorDay();
        PlanVersionId plan = next.plan();
        for (ScheduledChange change : scheduled) {
            if (!change.effectiveDate().isAfter(next.start())) {
                switch (change.request().type()) {
                    case ANCHOR_DAY -> anchorDay = change.request().anchorDay();
                    case PLAN -> plan = change.request().planVersionId();
                    default -> { }
                }
            }
        }
        return new NextCycle(next.number(), next.start(), anchorDay, plan);
    }

    private ChangePreview nextCycle(Subscription subscription, SubscriptionTerm term, ChangeRequest request, NextCycle next) {
        if (next.plan().equals(request.planVersionId())
                || request.anchorDay() != null && request.anchorDay() == next.anchorDay()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "그때의 조건과 같아 바뀌는 내용이 없다");
        }
        return cycle(subscription, term, request, new NextCycle(next.number(), next.start(),
                request.anchorDay() == null ? next.anchorDay() : request.anchorDay(),
                request.planVersionId() == null ? next.plan() : request.planVersionId()));
    }

    private ChangePreview cycle(Subscription subscription, SubscriptionTerm term, ChangeRequest request, NextCycle next) {
        CyclePlan cycle = calculator.plan(next.number(), next.start(), next.anchorDay(),
                catalog.billingPolicy(term.billingPolicyId()));
        PricedCharge charge = price(subscription, term, next.plan(), cycle);
        return new ChangePreview(request.type(), request.timing(), next.start(), current(subscription, term),
                new Conditions(SubscriptionStatus.ACTIVE, next.anchorDay(), next.plan()), cycle, charge.lines(),
                charge.total(), cycle.dueDate());
    }

    private PricedCharge price(Subscription subscription, SubscriptionTerm term, PlanVersionId plan, CyclePlan cycle) {
        DiscountPolicy discount = null;
        int ordinal = 1;
        if (term.discountPolicyId() != null) {
            discount = catalog.discountPolicy(term.discountPolicyId());
            ordinal += billing.countDiscountedCycles(subscription.id(), term.discountPolicyId())
                    + cycle.cycleNumber() - subscription.nextCycleNumber();
        }
        return calculator.price(catalog.planVersion(plan), discount, ordinal, cycle);
    }

    private ChangePreview upgradeNow(Subscription subscription, ChangeRequest request, LocalDate today) {
        BillingCycle cycle = billing.finalizedCycleOn(subscription.id(), today).orElseThrow(() ->
                new BusinessException(ErrorCode.INVALID_STATE, "이번 회차가 확정된 뒤에 바로 올릴 수 있다"));
        SubscriptionTerm term = subscriptions.termOn(subscription.id(), today);
        boolean discounted = term.discountPolicyId() != null && cycle.discountOrdinal() != null;
        PricedCharge difference = calculator.upgradeDifference(catalog.planVersion(term.planVersionId()),
                catalog.planVersion(request.planVersionId()),
                discounted ? catalog.discountPolicy(term.discountPolicyId()) : null,
                discounted ? cycle.discountOrdinal() : 1, cycle.plan(), today);
        Receivable receivable = receivables.findByCycle(cycle.id()).orElseThrow(() ->
                new BusinessException(ErrorCode.INVALID_STATE, "이번 회차의 채권이 없다"));
        return new ChangePreview(request.type(), request.timing(), today, current(subscription, term),
                new Conditions(SubscriptionStatus.ACTIVE, subscription.anchorDay(), request.planVersionId()), cycle.plan(),
                difference.lines(), difference.total(), additionalChargeDueDate(receivable, today));
    }

    /** 기한이 지났어도 미수가 남았으면 늦추지 않는다. 늦추면 업그레이드로 연체가 풀린다(Q33). */
    static LocalDate additionalChargeDueDate(Receivable receivable, LocalDate today) {
        boolean extend = today.isAfter(receivable.dueDate()) && receivable.balance().zero();
        return extend ? today.plusDays(ADDITIONAL_CHARGE_DUE_DAYS) : receivable.dueDate();
    }

    /** 이용 중이면 현재 회차가 끝나는 날(Q14, Q15). 진행 중인 회차가 없으면 다음 날이다. */
    private LocalDate stopDate(Subscription subscription, SubscriptionTerm term, LocalDate today) {
        if (subscription.status() == SubscriptionStatus.ACTIVE) {
            return project(subscription, term, start -> start.isAfter(today)).start();
        }
        return subscription.nextServiceStart().isAfter(today) ? subscription.nextServiceStart() : today.plusDays(1);
    }

    private ChangePreview stop(Subscription subscription, SubscriptionTerm term, ChangeRequest request, LocalDate date) {
        var status = request.type() == ChangeType.CANCEL ? SubscriptionStatus.CANCELLED : SubscriptionStatus.PAUSED;
        return new ChangePreview(request.type(), request.timing(), date, current(subscription, term),
                new Conditions(status, subscription.anchorDay(), term.planVersionId()), null, List.of(), null, null);
    }

    private static Conditions current(Subscription subscription, SubscriptionTerm term) {
        return new Conditions(subscription.status(), subscription.anchorDay(), term.planVersionId());
    }

    private ConfirmablePreview confirmable(ChangePreview preview) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return new ConfirmablePreview(preview, HexFormat.of().formatHex(digest.digest(
                    json.writeValueAsString(preview.comparable()).getBytes(StandardCharsets.UTF_8))));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
