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

    /** 자동결제 예정일을 옮긴다(R02-03). 이미 결제를 보냈으면 거부한다. */
    void moveTo(OperationContext context, ReceivableId receivableId, LocalDate collectionDate);

    /** 자동 회수를 중단한다(R04-07). 상각이나 차지백 뒤에 부른다. 보낸 결제의 결과 확인은 계속한다. */
    void stop(OperationContext context, ReceivableId receivableId, String reason);
}
