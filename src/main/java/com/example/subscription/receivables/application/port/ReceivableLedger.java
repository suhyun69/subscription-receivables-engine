package com.example.subscription.receivables.application.port;

import java.time.LocalDate;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;

/** 다른 모듈의 거래에 참여해 채권 원장에 기록한다. 금액을 바꾸는 방법은 {@link #post}뿐이다. */
public interface ReceivableLedger {

    /** 회차의 채권을 만든다. 금액은 0이고, 0원 회차가 아니면 이어서 {@link MovementKind#ORIGIN}을 기록한다. */
    ReceivableId open(OperationContext context, CycleId cycleId, SubscriptionId subscriptionId, CustomerId customerId,
            LocalDate dueDate, boolean zeroCharge);

    /**
     * 변동을 추가하고 같은 거래에서 잔액을 갱신한다. 정정액의 누계가 원래 금액을 넘거나 어느 금액이든
     * 0보다 작아지면 {@link ErrorCode#BALANCE_CHANGED}로 거부한다(R07-06, R08-05).
     *
     * <p>거래의 처음과 마지막을 비교해 잔액이 0이 됐으면 {@link EventType#RECEIVABLE_SETTLED}, 0에서 다시 생겼으면
     * {@link EventType#RECEIVABLE_REOPENED}를 한 번 낸다. 한 거래에서 여러 번 기록해도 중간 상태는 알리지 않는다.
     */
    Movement post(OperationContext context, ReceivableId id, NewMovement movement);

    /**
     * 이미 기한이 지난 회차에 추가 청구할 때 납부기한을 늦춘다(Q12). 앞당길 수는 없다. 미수잔액이 남아 있으면
     * {@link ErrorCode#INVALID_STATE}로 거부하므로(Q33) 추가 청구를 기록하기 전에 부른다.
     */
    void extendDueDate(OperationContext context, ReceivableId id, LocalDate dueDate);

    /**
     * 이의 제기를 표시하거나 푼다(Q20). 금액과 납부기한은 그대로다. 이미 그 상태면
     * {@link ErrorCode#INVALID_STATE}로 거부한다.
     */
    void setDisputed(OperationContext context, ReceivableId id, boolean disputed);
}
