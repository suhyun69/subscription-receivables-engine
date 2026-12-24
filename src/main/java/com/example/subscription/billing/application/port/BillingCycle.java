package com.example.subscription.billing.application.port;

import java.time.LocalDate;

import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.SubscriptionId;

/**
 * 청구 회차.
 *
 * @param discountOrdinal 할인에서 몇 번째 회차인가. 확정하기 전이거나 할인이 없으면 {@code null}
 * @param finalizedOn     확정한 날. 확정하기 전이면 {@code null}
 */
public record BillingCycle(CycleId id, SubscriptionId subscriptionId, CyclePlan plan, Integer discountOrdinal,
        LocalDate finalizedOn, long version) {

    public boolean finalized() {
        return finalizedOn != null;
    }
}
