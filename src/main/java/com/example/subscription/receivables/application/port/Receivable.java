package com.example.subscription.receivables.application.port;

import java.time.LocalDate;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;

/**
 * 채권.
 *
 * @param principal  P 순확정액
 * @param allocated  A 유효 충당액
 * @param writtenOff W 상각액
 * @param balance    B 미수잔액
 * @param zeroCharge 0원으로 확정한 회차의 채권인가
 * @param disputed   이의 제기 중인가(Q20)
 */
public record Receivable(ReceivableId id, CycleId cycleId, SubscriptionId subscriptionId, CustomerId customerId,
        LocalDate dueDate, boolean zeroCharge, boolean disputed, Money principal, Money allocated, Money writtenOff,
        Money balance) {

    public CollectionState state() {
        if (balance.positive()) {
            return allocated.positive() ? CollectionState.PARTIALLY_PAID : CollectionState.OPEN;
        }
        if (writtenOff.positive()) {
            return CollectionState.CLOSED_WRITTEN_OFF;
        }
        if (principal.positive()) {
            return CollectionState.PAID;
        }
        return zeroCharge ? CollectionState.ZERO_CHARGE : CollectionState.CLOSED_ADJUSTED;
    }

    /** 기한 당일까지는 연체가 아니다(R04-05, Q08). */
    public boolean overdueOn(LocalDate today) {
        return balance.positive() && today.isAfter(dueDate);
    }

    /** 승인할 때 본 금액과 지금 금액이 같은지 비교하는 값. */
    public String observedState() {
        return "P=" + principal.amount() + ",A=" + allocated.amount() + ",W=" + writtenOff.amount();
    }
}
