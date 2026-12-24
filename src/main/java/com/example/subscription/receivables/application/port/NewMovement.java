package com.example.subscription.receivables.application.port;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.finance.application.port.PostingDates;

/**
 * 기록할 변동.
 *
 * @param amount       0보다 큰 금액. 부호는 종류가 정한다
 * @param invoiceId    순확정액을 바꾸면 근거 문서, 아니면 {@code null}
 * @param allocationId 충당이나 충당 취소면 그 기록, 아니면 {@code null}
 * @param reverses     정정이면 원래 변동, 아니면 {@code null}
 * @param dates        충당처럼 귀속일을 따로 정했으면 그 날짜, 거래의 날짜를 쓰면 {@code null}
 */
public record NewMovement(MovementKind kind, Money amount, InvoiceId invoiceId, AllocationId allocationId,
        MovementId reverses, PostingDates dates) {

    public NewMovement {
        if (!amount.positive()) {
            throw new IllegalArgumentException("변동 금액은 0보다 커야 한다");
        }
    }

    public NewMovement(MovementKind kind, Money amount, InvoiceId invoiceId, AllocationId allocationId, MovementId reverses) {
        this(kind, amount, invoiceId, allocationId, reverses, null);
    }

    public static NewMovement ofInvoice(MovementKind kind, Money amount, InvoiceId invoiceId) {
        return new NewMovement(kind, amount, invoiceId, null, null);
    }

    /** @param dates 수납 쪽에 기록한 충당 취소의 날짜 */
    public static NewMovement unallocated(Money amount, AllocationId reversal, PostingDates dates) {
        return new NewMovement(MovementKind.UNALLOCATE, amount, null, reversal, null, dates);
    }

    public static NewMovement ofAllocation(MovementKind kind, Money amount, AllocationId allocationId) {
        return new NewMovement(kind, amount, null, allocationId, null);
    }

    /** @param dates {@link ReceivableLedger#allocationDates}로 정한 날짜. 수납 쪽 기록과 같아야 한다 */
    public static NewMovement allocated(Money amount, AllocationId allocationId, PostingDates dates) {
        return new NewMovement(MovementKind.ALLOCATE, amount, null, allocationId, null, dates);
    }

    /**
     * 잘못한 감액을 되돌린다(R07-06).
     *
     * @param invoiceId 되돌린 만큼 다시 청구하는 추가 청구 문서
     * @param original  되돌릴 감액 거래
     */
    public static NewMovement reverseCredit(Money amount, InvoiceId invoiceId, MovementId original) {
        return new NewMovement(MovementKind.REVERSE_CREDIT, amount, invoiceId, null, original);
    }

    public static NewMovement writeOff(Money amount) {
        return new NewMovement(MovementKind.WRITE_OFF, amount, null, null, null);
    }

    public static NewMovement reverseWriteOff(Money amount, MovementId original) {
        return new NewMovement(MovementKind.REVERSE_WRITE_OFF, amount, null, null, original);
    }
}
