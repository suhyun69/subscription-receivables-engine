package com.example.subscription.finance.application.port;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.security.Actor;

/**
 * 진행 중인 거래. {@link Operations}만 만든다.
 *
 * <p>이 값을 첫 인자로 받는 메서드는 호출한 쪽의 트랜잭션에 참여한다. 스스로 트랜잭션을 열지 않고,
 * 고객의 자료를 다루면 {@link #requireCustomer}로 잠긴 고객인지 확인한다.
 */
public interface OperationContext {

    OperationId id();

    Actor actor();

    /** 잠근 고객. 고객이 없는 거래면 비어 있다. */
    Optional<CustomerId> customerId();

    String reason();

    /** 저장 시각. 고객 락을 잡은 뒤에 정하고, 한 거래의 모든 기록이 같은 값을 쓴다. */
    Instant recordedAt();

    /** 처리를 시작한 날(서울). 자정에 락을 기다렸으면 {@link #recordedAt}의 날짜보다 하루 앞설 수 있다. */
    LocalDate today();

    /** 실제로 일어난 날. */
    LocalDate occurredOn();

    /** 금액이 귀속되는 날. {@link #occurredOn}이 마감됐으면 다음 열린 날짜다(Q24). */
    LocalDate postingDate();

    /** 이 거래가 잠근 고객의 자료가 아니면 거부한다. */
    void requireCustomer(CustomerId owner);

    /** 변경 이력을 남긴다. 한 거래에 하나 이상 있어야 저장된다(R06-03). */
    void audit(AuditEntry entry);

    /** 업무 결과를 외부로 전달할 목록에 넣는다. 거래가 저장될 때만 전달된다(R06-04). */
    void publish(DomainEvent event);

    /**
     * 업무 처리가 끝난 뒤 저장하기 직전에 한 번 실행한다. 거래의 처음과 마지막을 비교할 때 쓴다.
     * 같은 {@code key}로 여러 번 부르면 처음 것만 실행한다.
     */
    void beforeSave(Object key, Runnable action);
}
