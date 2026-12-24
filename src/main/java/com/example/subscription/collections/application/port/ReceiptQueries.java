package com.example.subscription.collections.application.port;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.finance.application.port.PostingDates;

/** 수납과 충당의 조회. 금액을 정하는 처리는 고객 락을 잡은 거래 안에서 읽는다. */
public interface ReceiptQueries {

    Receipt get(ReceiptId id);

    /** 그 외부 거래의 취소되지 않은 수납. 거래마다 최대 하나다(Q45). */
    Optional<Receipt> findByTransaction(String source, String sourceAccount, String externalTxnId);

    /** 확인된 환불, 차지백, 강제 취소. 한 번 저장하면 바뀌지 않는다. */
    Optional<ConfirmedReturn> findReturn(String source, String externalTxnId);

    record ConfirmedReturn(UUID id, ReceiptId receiptId, ReceiptLedger.ReturnKind kind, Money amount, RefundId refundId,
            Instant occurredAt) {
    }

    List<Receipt> findByCustomer(CustomerId customerId);

    /** 채권에 남아 있는 유효 충당. 가장 나중에 기록한 것부터고, 한 거래에서 기록한 것끼리도 순서가 있다(Q05). */
    List<Allocation> effectiveAllocationsOf(ReceivableId receivableId);

    /** 수납에서 나간 모든 충당과 취소. 기록한 순서다. */
    List<Allocation> allocationsOf(ReceiptId receiptId);

    Allocation allocation(AllocationId id);

    /** 충당이나 충당 취소를 기록한 날짜. 채권 원장에도 같은 날짜로 기록한다. */
    PostingDates datesOf(AllocationId id);

    /**
     * 이 금액을 충당하거나 반환할 수 있는 첫 날(Q54, Q59). 그날부터 오늘까지 모든 날의 미충당액이 이 금액 이상이다. 처음부터 그랬으면
     * 입금일이다. 환불하려고 묶은 금액은 아직 미충당이므로 빼지 않는다.
     */
    LocalDate unallocatedSince(ReceiptId id, Money amount, LocalDate today);
}
