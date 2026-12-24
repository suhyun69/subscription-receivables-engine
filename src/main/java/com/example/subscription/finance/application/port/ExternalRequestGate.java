package com.example.subscription.finance.application.port;

/**
 * 결제와 환불 요청의 차단 스위치(R08-06, Q27).
 *
 * <p>설정의 복구 번호가 DB에 저장된 번호와 다르면 백업에서 복원된 것으로 보고 막는다.
 */
public interface ExternalRequestGate {

    boolean isOpen();

    /**
     * 막혀 있으면 거부한다. 결제나 환불을 보내기로 저장하는 거래 안에서 부른다.
     * 그 거래가 끝날 때까지 스위치가 바뀌지 않는다.
     */
    void requireOpen(OperationContext context);

    /** 결제사와 은행 자료의 대조가 끝났음을 기록한다. */
    void markReconciled(OperationContext context);

    /** 사람이 다시 켠다. 지금 복구 번호로 대조를 끝내지 않았으면 거부한다. */
    void turnOn(OperationContext context);

    void turnOff(OperationContext context);
}
