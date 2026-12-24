package com.example.subscription.finance.application.port;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;

/**
 * 거래 실행기. 저장된 값을 바꾸는 모든 처리는 이것을 지난다.
 *
 * <p>요청 번호 확인, 마감 확인, 고객 락, 업무 처리, 변경 이력과 Outbox 저장을 DB 트랜잭션 하나로 묶는다.
 * 업무 처리가 예외를 던지면 아무것도 남지 않고, 같은 요청 번호를 다시 쓸 수 있다.
 */
public interface Operations {

    /**
     * 거래를 실행한다. 같은 요청 번호가 이미 처리됐으면 다시 실행하지 않고 저장된 결과를 돌려준다.
     *
     * <p>이미 열린 트랜잭션 안에서는 부를 수 없다. 교착이나 락 대기 초과면 정해진 횟수만큼 처음부터 다시 하므로
     * {@code work}는 DB 말고는 아무것도 바꾸지 않아야 하고, 외부를 호출하면 안 된다.
     *
     * @param resultType JSON으로 저장했다가 돌려줄 결과 타입
     * @throws BusinessException 같은 요청 번호에 내용이 다르면 {@link ErrorCode#IDEMPOTENCY_CONFLICT}
     */
    <T> T execute(OperationCommand command, Class<T> resultType, OperationWork<T> work);

    /**
     * 이 고객의 진행 중인 거래가 끝날 때까지 기다린다. 저장 시각은 고객 락을 잡은 뒤에 정하므로, 돌아온 뒤에
     * 끝나는 거래의 저장 시각은 부른 때보다 앞서지 않는다. 저장 시각으로 과거를 조회하기 직전에 부른다(R08-03).
     */
    void awaitInProgress(CustomerId customerId);

    /**
     * 모든 고객의 진행 중인 거래가 끝날 때까지 기다린다. 여러 고객의 과거 합계를 저장 시각으로 조회하기 직전에 부른다(R08-03).
     *
     * <p>기다리는 동안 새 거래도 시작하지 못하므로 고객 하나를 조회할 때는 {@link #awaitInProgress}를 쓴다.
     * 트랜잭션 안에서는 부를 수 없다. 오래 걸리는 거래가 있으면 락 대기 초과로 실패하며, 그때는 답하지 말고 다시 요청받는다.
     */
    void awaitAllInProgress();
}
