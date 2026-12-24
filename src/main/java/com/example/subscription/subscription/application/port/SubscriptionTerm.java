package com.example.subscription.subscription.application.port;

import java.time.LocalDate;
import java.util.UUID;

import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;

/**
 * 계약 조건.
 *
 * @param discountPolicyId 할인이 없으면 {@code null}
 */
public record SubscriptionTerm(UUID id, PlanVersionId planVersionId, PolicyVersionId billingPolicyId,
        PolicyVersionId discountPolicyId, PolicyVersionId dunningPolicyId, LocalDate effectiveFrom) {
}
