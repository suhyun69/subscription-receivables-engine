package com.example.subscription.payment.domain;

/** 채권 하나의 자동 회수 상태(TD-12). */
public enum CollectionStatus {
    /** 첫 결제나 다시 시작한 뒤의 결제를 기다린다. */
    SCHEDULED,
    /** 결제를 보냈다. */
    IN_FLIGHT,
    /** 보낸 결제의 결과를 모른다. 확인될 때까지 새 결제를 만들지 않는다(R03-04). */
    VERIFYING,
    WAITING_RETRY,
    /** 결제수단이 없거나 쓸 수 없다. 바뀔 때까지 멈춘다(Q06). */
    NEEDS_METHOD,
    /** 자동으로 더 결제하지 않는다. 남은 금액은 담당자가 처리한다. */
    EXHAUSTED,
    /** 담당자나 상각, 차지백이 중단했다. 다시 시작하지 않는다(Q37). */
    STOPPED,
    /** 받을 돈이 없어 끝났다. */
    CLOSED
}
