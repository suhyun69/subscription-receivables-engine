package com.example.subscription.payment.domain;

/** 결제 시도의 상태(TD-11). */
public enum AttemptStatus {
    PREPARED,
    /** 보내기 전에 필요 없어졌다. 횟수에 들지 않는다. */
    CANCELLED_UNSENT,
    /** 보내기로 저장했다. 그 뒤에 죽었으면 보냈는지 알 수 없다. */
    DISPATCHING,
    UNKNOWN,
    SUCCEEDED,
    FAILED
}
