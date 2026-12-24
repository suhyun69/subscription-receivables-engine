package com.example.subscription.payment.domain;

/** 결제 시도의 종류. 만든 뒤에 바뀌지 않는다. */
public enum AttemptKind {
    /** 예정일의 자동결제. 첫 결제와 재시도를 합쳐 한도까지만 보낸다(R04-02). */
    AUTOMATIC,
    /** 고객이 직접 낸 결제. 횟수에 넣지 않고 자동결제의 예정일도 바꾸지 않는다(Q47). */
    DIRECT,
    /**
     * 백업에서 복원해 사라진 결제를 결제사에서 확인해 다시 등록한 것(Q48). 자동결제였는지 고객이 직접 냈는지 알 수
     * 없어서, 한도를 넘지 않도록 자동결제처럼 횟수에 넣는다.
     */
    RECOVERED
}
