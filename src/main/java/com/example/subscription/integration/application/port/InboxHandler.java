package com.example.subscription.integration.application.port;

/** 외부 메시지의 처리. 메시지를 맡은 모듈이 빈으로 구현한다. */
public interface InboxHandler {

    /** 이 메시지를 처리할 수 있는가. */
    boolean supports(InboxMessage message);

    /**
     * 메시지를 처리한다. 트랜잭션 밖에서 불리고, 같은 메시지로 여러 번 불릴 수 있다.
     * 예외를 던지면 나중에 다시 부른다.
     *
     * @return 짝이 되는 요청이 없는 것처럼 사람이 봐야 하면 {@link Outcome#NEEDS_REVIEW}
     */
    Outcome handle(InboxMessage message);

    enum Outcome { PROCESSED, NEEDS_REVIEW }
}
