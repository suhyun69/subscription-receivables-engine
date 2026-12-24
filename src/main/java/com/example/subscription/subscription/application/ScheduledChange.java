package com.example.subscription.subscription.application;

import java.time.Instant;
import java.time.LocalDate;

import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaVariable;

/** 고객이 확인한 변경. 즉시 적용한 변경도 적용된 상태로 남는다. */
@TlaVariable("R01.chg")
public record ScheduledChange(ChangeId id, SubscriptionId subscriptionId, ChangeRequest request, LocalDate effectiveDate,
        ChangeStatus status, ChangePreview preview, String previewDigest, String reason, String requestedBy,
        String consentRef, String heldReason, OperationId appliedOperationId, Instant appliedAt, Instant createdAt) {
}
