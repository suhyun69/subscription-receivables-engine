package com.example.subscription.finance.refund;

import java.time.Instant;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.tla.TlaVariable;

/**
 * 환불 요청.
 *
 * @param requestKey    결제사에 보내는 요청 번호. 다시 보내거나 결과를 조회할 때도 같다
 * @param providerTxnId 성공했을 때의 결제사 거래 번호
 * @param sendBlocked   반영하지 못한 차지백이나 강제 취소가 있는 수납이라 결제사에 보내지 않는가
 */
@TlaVariable("R07.rf")
public record Refund(RefundId id, ReceiptId receiptId, CustomerId customerId, Money amount, RefundStatus status,
        String provider, String requestKey, String providerTxnId, ApprovalId approvalId, String reason,
        Instant requestedAt, Instant dispatchedAt, Instant resolvedAt, String failureReason, boolean sendBlocked) {
}
