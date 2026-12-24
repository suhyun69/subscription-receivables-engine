package com.example.subscription.receivables.application.port;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;

/**
 * 기록할 변동.
 *
 * @param amount       0보다 큰 금액. 부호는 종류가 정한다
 * @param invoiceId    순확정액을 바꾸면 근거 문서, 아니면 {@code null}
 * @param allocationId 충당이나 충당 취소면 그 기록, 아니면 {@code null}
 * @param reverses     정정이면 원래 변동, 아니면 {@code null}
 */
public record NewMovement(MovementKind kind, Money amount, InvoiceId invoiceId, AllocationId allocationId,
        MovementId reverses) {

    public NewMovement {
        if (!amount.positive()) {
            throw new IllegalArgumentException("변동 금액은 0보다 커야 한다");
        }
    }

    public static NewMovement ofInvoice(MovementKind kind, Money amount, InvoiceId invoiceId) {
        return new NewMovement(kind, amount, invoiceId, null, null);
    }

    public static NewMovement ofAllocation(MovementKind kind, Money amount, AllocationId allocationId) {
        return new NewMovement(kind, amount, null, allocationId, null);
    }

    public static NewMovement writeOff(Money amount) {
        return new NewMovement(MovementKind.WRITE_OFF, amount, null, null, null);
    }

    public static NewMovement reverseWriteOff(Money amount, MovementId original) {
        return new NewMovement(MovementKind.REVERSE_WRITE_OFF, amount, null, null, original);
    }
}
