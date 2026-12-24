package com.example.subscription.finance.application.port;

import java.util.Map;
import java.util.UUID;

/**
 * 업무 결과.
 *
 * @param aggregateId 유형이 가리키는 대상의 번호
 * @param payload     전달할 내용. 개인정보와 결제 토큰은 넣지 않는다
 */
public record DomainEvent(EventType type, UUID aggregateId, Map<String, Object> payload) {

    public DomainEvent {
        payload = Map.copyOf(payload);
    }
}
