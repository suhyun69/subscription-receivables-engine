package com.example.subscription.integration.delivery;

/**
 * 업무 결과를 받는 외부 시스템. 실제 시스템이 정해지면 빈으로 구현한다. 빈이 없으면 보내지 않고 대기로 남긴다.
 *
 * <p>DB 트랜잭션 밖에서 불리고, 같은 이벤트로 여러 번 불릴 수 있다. 응답 제한 시간은
 * {@link OutboxDispatcher#LEASE}보다 짧아야 한다. 넘기면 다른 작업 프로세스가 같은 건을 다시 보낸다.
 */
public interface ExternalSystem {

    /** 외부 시스템이 받았다고 확인했을 때만 돌아온다. 확인하지 못했으면 {@link DeliveryFailedException}을 던진다. */
    void send(OutboxEvent event);
}
