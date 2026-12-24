package com.example.subscription.finance.application;

import java.util.Map;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.Receivable;

/** 채권이 생기거나 금액이 조정됐음을 알리는 이벤트. 완납과 재개는 채권 원장이, 청구 문서는 billing이 알린다. */
public final class ReceivableEvents {

    /** 조정의 종류. 받는 쪽이 같은 {@code RECEIVABLE_ADJUSTED}를 구분한다. */
    public enum Adjustment {
        ADD_CHARGE, CREDIT, REVERSE_CREDIT, VOID, REISSUE, VOID_AND_REISSUE, WRITE_OFF, REVERSE_WRITE_OFF
    }

    private ReceivableEvents() {
    }

    /** @param amount 처음 확정한 금액. 0원 회차면 0이다 */
    public static void opened(OperationContext context, Receivable receivable, Money amount, InvoiceId invoiceId) {
        context.publish(new DomainEvent(EventType.RECEIVABLE_OPENED, receivable.id().value(), Map.of(
                "customerId", receivable.customerId().toString(), "cycleId", receivable.cycleId().toString(),
                "invoiceId", invoiceId.toString(), "amountMinor", amount.amount(),
                "balanceMinor", receivable.balance().amount(), "currency", "KRW", "dueDate", receivable.dueDate())));
    }

    /**
     * 한 거래로 달라진 금액을 알린다. {@code amountMinor}는 미수잔액의 변화이고, 늘었으면 양수다.
     *
     * @param before 거래가 바꾸기 전의 채권
     * @param after  거래가 바꾼 뒤의 채권
     */
    public static void adjusted(OperationContext context, Adjustment adjustment, Receivable before, Receivable after) {
        EventType type = adjustment == Adjustment.WRITE_OFF ? EventType.RECEIVABLE_WRITTEN_OFF : EventType.RECEIVABLE_ADJUSTED;
        context.publish(new DomainEvent(type, after.id().value(), Map.of(
                "customerId", after.customerId().toString(), "cycleId", after.cycleId().toString(),
                "adjustment", adjustment.name(),
                "amountMinor", after.balance().minus(before.balance()).amount(),
                "principalChangeMinor", after.principal().minus(before.principal()).amount(),
                "allocatedChangeMinor", after.allocated().minus(before.allocated()).amount(),
                "writtenOffChangeMinor", after.writtenOff().minus(before.writtenOff()).amount(),
                "balanceMinor", after.balance().amount(), "currency", "KRW", "dueDate", after.dueDate())));
    }
}
