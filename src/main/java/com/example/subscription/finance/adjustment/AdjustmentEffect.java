package com.example.subscription.finance.adjustment;

import java.time.LocalDate;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.receivables.application.port.Receivable;

/**
 * 승인을 실행하면 바뀌는 금액. 승인자가 보는 값과 실행하는 값이 같도록 한 번만 계산한다.
 *
 * @param reversedWriteOff    되돌리는 상각
 * @param releasedAllocation  푸는 충당. 미충당 수납금으로 남는다(R07-03)
 * @param reallocated         푼 돈에서 대체 청구에 다시 충당하는 금액(Q22)
 * @param dueDate             오늘 실행한 뒤의 납부기한. 추가로 청구하거나 재발행할 때만 달라진다(Q42)
 */
record AdjustmentEffect(ReceivableId receivableId, Amounts before, Money reversedWriteOff, Money releasedAllocation,
        Money reallocated, Amounts after, LocalDate dueDate) {

    /** @param balance 미수잔액 */
    record Amounts(Money principal, Money allocated, Money writtenOff, Money balance) {

        static Amounts of(Money principal, Money allocated, Money writtenOff) {
            return new Amounts(principal, allocated, writtenOff, principal.minus(allocated).minus(writtenOff));
        }

        static Amounts of(Receivable receivable) {
            return of(receivable.principal(), receivable.allocated(), receivable.writtenOff());
        }
    }

    /** 순확정액을 줄인다. 넘치는 만큼 상각을 먼저 되돌리고, 그래도 넘으면 충당을 푼다(Q05). */
    static AdjustmentEffect reducePrincipal(Receivable receivable, Money principal) {
        Amounts before = Amounts.of(receivable);
        Money excess = before.allocated().plus(before.writtenOff()).minus(principal).max(Money.ZERO);
        Money writeOff = excess.min(before.writtenOff());
        Money allocation = excess.minus(writeOff);
        return new AdjustmentEffect(receivable.id(), before, writeOff, allocation, Money.ZERO,
                Amounts.of(principal, before.allocated().minus(allocation), before.writtenOff().minus(writeOff)),
                receivable.dueDate());
    }

    /** 상각액만 바꾼다. */
    static AdjustmentEffect changeWriteOff(Receivable receivable, Money writtenOff) {
        Amounts before = Amounts.of(receivable);
        return new AdjustmentEffect(receivable.id(), before, before.writtenOff().minus(writtenOff).max(Money.ZERO),
                Money.ZERO, Money.ZERO, Amounts.of(before.principal(), before.allocated(), writtenOff),
                receivable.dueDate());
    }

    /** 순확정액을 늘린다. 이미 있는 충당과 상각은 그대로다. */
    static AdjustmentEffect addPrincipal(Receivable receivable, Money amount, LocalDate dueDate) {
        Amounts before = Amounts.of(receivable);
        return new AdjustmentEffect(receivable.id(), before, Money.ZERO, Money.ZERO, Money.ZERO,
                Amounts.of(before.principal().plus(amount), before.allocated(), before.writtenOff()), dueDate);
    }

    /** 모두 취소한 뒤 대체 청구를 더한다. */
    AdjustmentEffect thenReissue(Money total, boolean reallocate, LocalDate dueDate) {
        Money again = reallocate ? releasedAllocation.min(total) : Money.ZERO;
        return new AdjustmentEffect(receivableId, before, reversedWriteOff, releasedAllocation, again,
                Amounts.of(total, again, Money.ZERO), dueDate);
    }
}
