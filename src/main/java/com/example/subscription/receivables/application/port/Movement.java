package com.example.subscription.receivables.application.port;

import java.time.Instant;
import java.time.LocalDate;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.id.ReceivableId;

/**
 * 저장된 변동(R08-02).
 *
 * @param amount       미수잔액 기준 부호가 붙은 금액
 * @param occurredOn   실제로 일어난 날
 * @param postingDate  귀속되는 날
 */
public record Movement(MovementId id, ReceivableId receivableId, int seq, OperationId operationId, MovementKind kind,
        Money amount, Money balanceAfter, InvoiceId invoiceId, AllocationId allocationId, MovementId reverses,
        String reason, LocalDate occurredOn, LocalDate postingDate, Instant recordedAt) {
}
