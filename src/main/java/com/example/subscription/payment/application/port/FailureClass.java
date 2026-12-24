package com.example.subscription.payment.application.port;

/** 확정 실패의 원인(R04-01, Q06). */
public enum FailureClass {
    /** 일시적 장애. 다음 예정일에 재시도한다. */
    TRANSIENT,
    /** 한도 초과. 다음 예정일에 재시도한다. */
    LIMIT_EXCEEDED,
    /** 만료되거나 쓸 수 없는 수단. 바뀔 때까지 멈춘다. */
    METHOD_INVALID,
    OTHER
}
