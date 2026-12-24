package com.example.subscription.integration.delivery;

import java.time.Instant;
import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.EventType;

/**
 * 담당자가 보는 전달 한 건.
 *
 * @param attempts      실패한 횟수. 담당자가 다시 보내게 하면 0부터 다시 센다
 * @param nextAttemptAt 대기 중이면 다음에 보낼 시각
 * @param lastError     마지막 실패 사유
 * @param finishedAt    전달되거나 담당자가 끝낸 시각
 */
public record Delivery(EventId eventId, Destination destination, @TlaVariable("R06.outbox") DeliveryStatus status,
        @TlaVariable("R06.tries") int attempts, Instant nextAttemptAt, String lastError, Instant finishedAt,
        String handledBy, String handledReason, EventType type, String aggregateType, UUID aggregateId,
        CustomerId customerId, OperationId operationId, Instant occurredAt) {
}
