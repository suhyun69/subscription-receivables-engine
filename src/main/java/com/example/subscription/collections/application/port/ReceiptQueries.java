package com.example.subscription.collections.application.port;

import java.util.List;
import java.util.Optional;

import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;

/** 수납과 충당의 조회. 금액을 정하는 처리는 고객 락을 잡은 거래 안에서 읽는다. */
public interface ReceiptQueries {

    Receipt get(ReceiptId id);

    Optional<Receipt> findByTransaction(String source, String sourceAccount, String externalTxnId);

    List<Receipt> findByCustomer(CustomerId customerId);

    /** 채권에 남아 있는 유효 충당. 가장 나중에 기록한 것부터고, 한 거래에서 기록한 것끼리도 순서가 있다(Q05). */
    List<Allocation> effectiveAllocationsOf(ReceivableId receivableId);

    /** 수납에서 나간 모든 충당과 취소. 기록한 순서다. */
    List<Allocation> allocationsOf(ReceiptId receiptId);

    Allocation allocation(AllocationId id);
}
