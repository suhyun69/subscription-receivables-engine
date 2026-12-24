package com.example.subscription.reporting.application;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.reporting.application.BillingSummary.BillingStatus;
import com.example.subscription.reporting.application.BillingSummary.Cycle;
import com.example.subscription.reporting.application.BillingSummary.Payment;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.stereotype.Component;

/** 다음 회차의 청구 예정. {@code GET /subscriptions/{id}/cycles}와 같은 조건으로 계산한다. */
@Component
class BillingForecast {

    private final SubscriptionQueries subscriptions;
    private final CatalogQueries catalog;
    private final BillingQueries billing;
    private final CycleCalculator calculator;

    BillingForecast(SubscriptionQueries subscriptions, CatalogQueries catalog, BillingQueries billing,
            CycleCalculator calculator) {
        this.subscriptions = subscriptions;
        this.catalog = catalog;
        this.billing = billing;
        this.calculator = calculator;
    }

    Cycle next(Subscription subscription) {
        SubscriptionTerm term = subscriptions.termOn(subscription.id(), subscription.nextServiceStart());
        CyclePlan planned = calculator.plan(subscription.nextCycleNumber(), subscription.nextServiceStart(),
                subscription.anchorDay(), catalog.billingPolicy(term.billingPolicyId()));
        // 저장된 날짜가 지금 조건과 같을 때만 저장된 것을 보인다. 옮긴 자동결제 예정일이 여기에 있다.
        BillingCycle saved = billing.cyclesOf(subscription.id()).stream()
                .filter(cycle -> cycle.plan().cycleNumber() == planned.cycleNumber()).findFirst().orElse(null);
        CyclePlan shown = saved != null && saved.plan().period().equals(planned.period()) ? saved.plan() : planned;
        DiscountPolicy discount = term.discountPolicyId() == null ? null : catalog.discountPolicy(term.discountPolicyId());
        int ordinal = discount == null ? 0 : billing.countDiscountedCycles(subscription.id(), term.discountPolicyId()) + 1;
        long expected = calculator.price(catalog.planVersion(term.planVersionId()), discount, ordinal, shown).total().amount();
        return new Cycle(saved == null ? null : saved.id().value(), shown.cycleNumber(), BillingStatus.PLANNED,
                subscriptions.hasUnappliedChange(subscription.id(), subscription.nextServiceStart()), shown.period().start(),
                shown.period().end(), shown.billingDate(), shown.dueDate(), expected, null,
                new Payment(null, expected > 0 ? shown.collectionDate() : null, null));
    }
}
