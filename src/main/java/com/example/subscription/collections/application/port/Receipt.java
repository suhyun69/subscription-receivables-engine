package com.example.subscription.collections.application.port;

import java.time.Instant;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;

/**
 * 수납.
 *
 * @param customerId 입금자를 모르면 {@code null}
 * @param gross      G 받은 금액
 * @param returned   R 반환이 확인된 금액
 * @param allocated  A 유효 충당액
 * @param reserved   H 결과를 기다리는 환불 금액
 */
public record Receipt(ReceiptId id, CustomerId customerId, NewReceipt.Method method, String source,
        String sourceAccount, String externalTxnId, String payerName, Instant receivedAt, Money gross, Money returned,
        Money allocated, Money reserved) {

    /** U 미충당 수납금. */
    public Money unallocated() {
        return gross.minus(returned).minus(allocated);
    }

    /** 충당하거나 환불할 수 있는 금액. 결과를 기다리는 환불 금액은 뺀다(R07-08). */
    public Money available() {
        return unallocated().minus(reserved);
    }

    /** 승인할 때 본 금액과 지금 금액이 같은지 비교하는 값. */
    public String observedState() {
        return "G=" + gross.amount() + ",R=" + returned.amount() + ",A=" + allocated.amount() + ",H=" + reserved.amount();
    }
}
