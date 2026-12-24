package com.example.subscription.finance.application.port;

/**
 * 승인받아 실행하는 거래 하나. 거래를 맡은 모듈이 유형마다 빈 하나로 구현한다.
 *
 * <p>실행할 내용은 승인 요청에 저장된 {@code P}뿐이다. 실행할 때 금액을 다시 받지 않으므로
 * 승인된 내용과 다르게 실행할 수 없다(R07-07).
 *
 * @param <P> 승인받을 내용. JSON으로 바꿀 수 있는 record
 */
public interface ApprovedAction<P> {

    ApprovalType type();

    Class<P> proposalType();

    /** 요청할 수 있는 내용인지 확인한다. 고객 락을 잡은 거래 안에서 불린다. */
    void validate(OperationContext context, P proposal);

    /**
     * 판단의 근거가 되는 지금의 잔액과 금액. 요청할 때와 승인할 때, 실행할 때의 값이 다르면
     * 실행하지 않고 다시 승인받는다(Q04). 예: {@code "P=10000,A=0,W=0"}
     */
    String observedState(P proposal);

    /** 승인된 내용을 실행한다. 승인 상태와 {@link #observedState}는 이미 확인됐다. */
    void execute(OperationContext context, P proposal);
}
