package com.example.subscription.integration.delivery;

/** 대상 하나로 보내는 방법. */
public interface DeliveryChannel {

    Destination destination();

    /** 보낼 곳이 연결돼 있는가. 아니면 가져가지 않는다. */
    boolean available();

    /**
     * 보낸다. DB 트랜잭션 밖에서 불린다. 받았다고 확인하지 못하면 예외를 던진다.
     *
     * @return 전달 완료와 같은 트랜잭션에서 저장할 것
     */
    Runnable deliver(OutboxEvent event);
}
