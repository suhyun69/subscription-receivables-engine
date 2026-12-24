package com.example.subscription.receivables.application.port;

import java.time.LocalDate;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.PostingDates;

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
     * 충당의 귀속일(Q50, Q53, Q54). {@code from}부터 차례로 보아, 그날과 그 뒤 오늘까지 모든 날의 기준일 잔액이 충당액 이상인
     * 첫 날이다. 그래서 충당한 뒤에도 과거 어느 날의 잔액이 0보다 작아지지 않는다. 그런 날이 없으면 오늘이고, 정한 날이
     * 마감됐으면 다음 열린 날짜에 넣는다. 명세의 {@code R08.AllocDay}다.
     *
     * @param from 수납 쪽에서 충당할 수 있는 첫 날. {@code ReceiptQueries.unallocatedSince}로 구한다
     */
    PostingDates allocationDates(OperationContext context, ReceivableId id, Money amount, LocalDate from);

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
