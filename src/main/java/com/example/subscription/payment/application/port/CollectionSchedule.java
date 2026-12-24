package com.example.subscription.payment.application.port;

import java.time.LocalDate;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.port.OperationContext;

/** 채권의 자동 회수 일정. */
public interface CollectionSchedule {

    /** 새 채권의 자동결제를 예약한다. 0원 회차에는 부르지 않는다(Q19). */
    void open(OperationContext context, ReceivableId receivableId, CustomerId customerId, PolicyVersionId dunningPolicyId,
            LocalDate collectionDate);

    /**
     * 즉시 업그레이드의 추가 청구 뒤에 부른다(Q34). 회수가 끝난 채권이면 {@code collectionDate}에 자동결제를 다시
     * 예약하고, 재시도 간격도 이 날부터 센다. 보낸 횟수는 이어서 세며 이날의 결제도 남은 횟수에 든다(R04-02).
     *
     * <p>남은 횟수가 없으면 예약하지 않고 담당자가 처리할 대상으로 남긴다. 아직 회수 중이면 기존 일정을 그대로 두고,
     * 중단된 회수는 다시 시작하지 않는다. 0원 회차라 일정이 없으면 이 메서드 대신 {@link #open}을 부른다.
     */
    void reopen(OperationContext context, ReceivableId receivableId, LocalDate collectionDate);

    /** 자동결제 예정일을 옮긴다(R02-03). 이미 결제를 보냈으면 거부한다. */
    void moveTo(OperationContext context, ReceivableId receivableId, LocalDate collectionDate);

    /** 자동 회수를 중단한다(R04-07). 상각이나 차지백 뒤에 부른다. 보낸 결제의 결과 확인은 계속한다. */
    void stop(OperationContext context, ReceivableId receivableId, String reason);
}
