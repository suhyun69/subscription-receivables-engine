package com.example.subscription.integration.delivery;

import java.time.Instant;
import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.finance.application.port.EventType;
import tools.jackson.databind.JsonNode;

/**
 * 저장된 업무 결과(TD-15.1).
 *
 * @param eventId       다시 보내도 바뀌지 않는다. 받는 쪽이 이 번호로 중복을 거른다
 * @param position      저장된 순서. 같은 고객의 이벤트는 나중 것이 크다. 재시도 때문에 순서가 바뀌어 도착할 수 있다
 * @param customerId    고객을 모르는 거래면 {@code null}
 * @param correlationId 이 결과를 만든 거래
 */
public record OutboxEvent(EventId eventId, long position, EventType type, int schemaVersion, String aggregateType,
        UUID aggregateId, CustomerId customerId, Instant occurredAt, OperationId correlationId, JsonNode payload) {
}
