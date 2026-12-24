package com.example.subscription.collections.application.port;

import java.time.Instant;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;

/**
 * 충당 기록.
 *
 * @param amount    충당이면 양수, 취소면 음수
 * @param reverses  취소면 원래 충당, 아니면 {@code null}
 * @param effective 충당이면 취소하고 남은 금액, 취소 기록이면 0
 */
public record Allocation(AllocationId id, ReceiptId receiptId, ReceivableId receivableId, Money amount,
        AllocationId reverses, Money effective, String reason, String actorId, Instant recordedAt) {
}
