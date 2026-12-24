package com.example.subscription.finance.application.port;

import java.util.Map;
import java.util.UUID;

/**
 * 업무 결과.
 *
 * <p>금액은 원 단위 정수이고 이름이 {@code Minor}로 끝난다. 그 이벤트의 대표 금액은 {@code amountMinor}, 반영한 뒤의
 * 미수잔액은 {@code balanceMinor}다. 금액이 있으면 {@code currency}도 넣는다.
 *
 * @param aggregateId     유형이 가리키는 대상의 번호
 * @param payload         전달할 내용. 개인정보와 결제 토큰은 넣지 않는다
 * @param notifyCustomer  고객 안내도 요청하는가
 */
public record DomainEvent(EventType type, UUID aggregateId, Map<String, Object> payload, boolean notifyCustomer) {

    public DomainEvent {
        payload = Map.copyOf(payload);
        if (payload.containsKey("amount")) {
            throw new IllegalArgumentException("금액의 이름은 amountMinor다: " + type);
        }
    }

    /** 고객 안내는 유형이 정한 대로 한다. */
    public DomainEvent(EventType type, UUID aggregateId, Map<String, Object> payload) {
        this(type, aggregateId, payload, type.notifiesCustomer());
    }

    /** 외부 시스템에만 전달한다. */
    public DomainEvent withoutCustomerNotice() {
        return new DomainEvent(type, aggregateId, payload, false);
    }
}
