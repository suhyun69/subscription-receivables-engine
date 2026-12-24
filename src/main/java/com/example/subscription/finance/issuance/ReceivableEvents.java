package com.example.subscription.finance.issuance;

import java.util.Map;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.receivables.application.port.Receivable;

/** 채권이 생기거나 청구가 늘었음을 알리는 이벤트. 완납과 재개는 채권 원장이 알린다. */
final class ReceivableEvents {

    private ReceivableEvents() {
    }

    /**
     * @param after  이 거래를 반영한 채권
     * @param amount 이 거래로 늘어난 금액
     */
    static DomainEvent of(EventType type, Receivable after, Money amount, InvoiceId invoiceId) {
        return new DomainEvent(type, after.id().value(), Map.of(
                "customerId", after.customerId().toString(), "cycleId", after.cycleId().toString(),
                "invoiceId", invoiceId.toString(), "amountMinor", amount.amount(),
                "balanceMinor", after.balance().amount(), "currency", "KRW", "dueDate", after.dueDate()));
    }
}
