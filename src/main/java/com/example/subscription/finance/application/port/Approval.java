package com.example.subscription.finance.application.port;

import java.time.Instant;
import java.util.UUID;

import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.OperationId;
import tools.jackson.databind.JsonNode;

/**
 * 승인 요청.
 *
 * @param proposal            승인받을 내용
 * @param executedOperationId 실행한 거래. 실행하지 않았으면 {@code null}
 */
public record Approval(ApprovalId id, ApprovalType type, CustomerId customerId, UUID targetId, JsonNode proposal,
        String reason, ApprovalStatus status, String requestedBy, Instant requestedAt, String decidedBy,
        Instant decidedAt, String decisionReason, OperationId executedOperationId) {
}
