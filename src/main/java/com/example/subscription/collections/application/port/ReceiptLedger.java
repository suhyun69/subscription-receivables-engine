package com.example.subscription.collections.application.port;

import java.time.Instant;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.PostingDates;

/**
 * 다른 모듈의 거래에 참여해 수납과 충당을 기록한다. 채권의 금액은 건드리지 않으므로, 충당하거나 취소하면
 * 부르는 쪽이 같은 거래에서 채권 원장에도 기록한다.
 */
public interface ReceiptLedger {

    /** 수납을 저장한다. 같은 외부 거래가 있으면 새로 저장하지 않는다. 금액이나 고객이 다르면 거부한다. */
    Recorded record(OperationContext context, NewReceipt receipt);

    /**
     * 취소한 입금을 같은 거래번호로 다시 등록한다(Q45). 취소된 수납마다 한 번이다. 취소되지 않았거나 다른 거래의 수납을
     * 지정하면 거부한다. 같은 내용으로 이미 다시 등록했으면 새로 저장하지 않는다.
     */
    Recorded recordAgain(OperationContext context, NewReceipt receipt, ReceiptId cancelled);

    /** 입금자를 정한다. 한 번만 할 수 있다(R05-06). */
    void identify(OperationContext context, ReceiptId id, CustomerId customerId);

    /** 충당을 기록한다. 쓸 수 있는 금액을 넘으면 {@link ErrorCode#BALANCE_CHANGED}로 거부한다(R05-05). */
    AllocationId allocate(OperationContext context, ReceiptId id, ReceivableId receivableId, Money amount, String reason,
            PostingDates dates);

    /** 거래의 날짜에 귀속되는 충당. */
    default AllocationId allocate(OperationContext context, ReceiptId id, ReceivableId receivableId, Money amount,
            String reason) {
        return allocate(context, id, receivableId, amount, reason, PostingDates.of(context));
    }

    /** 충당을 전부나 일부 취소한다. 남은 유효 금액을 넘으면 거부한다(R05-07). 원래 충당보다 앞선 날에 귀속하지 않는다(Q55). */
    AllocationId reverseAllocation(OperationContext context, AllocationId id, Money amount, String reason);

    /** 환불을 요청하면서 금액을 묶는다(R07-08). */
    void reserveRefund(OperationContext context, ReceiptId id, RefundId refundId, Money amount);

    /** 환불이 확정 실패해 묶은 금액을 푼다. */
    void releaseRefund(OperationContext context, ReceiptId id, RefundId refundId, Money amount);

    /**
     * 돈이 나갔음을 확인한다. 환불이면 묶어 둔 금액에서, 아니면 쓸 수 있는 금액에서 뺀다. 모자라면 부르는 쪽이
     * 먼저 충당을 취소해야 한다(R07-04). 같은 외부 거래면 아무것도 바꾸지 않고 {@code false}를 돌려준다.
     */
    boolean confirmReturn(OperationContext context, ReceiptId id, Return confirmed);

    /**
     * 잘못 등록한 입금을 취소해 받은 돈 전액을 반환으로 기록한다(Q44). 원래 수납은 그대로 둔다. 카드 수납이거나, 묶인 환불이나
     * 반환된 금액이 있거나, 풀지 않은 충당이 있으면 거부한다.
     */
    void cancel(OperationContext context, ReceiptId id);

    /** @param created 이번에 새로 저장했는가 */
    record Recorded(ReceiptId id, boolean created) {
    }

    /** @param refundId 환불이면 그 번호, 아니면 {@code null} */
    record Return(ReturnKind kind, Money amount, String source, String externalTxnId, RefundId refundId, Instant occurredAt) {
    }

    enum ReturnKind { REFUND, CHARGEBACK, CANCELLATION }
}
