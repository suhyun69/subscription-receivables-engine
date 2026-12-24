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
 * @param provider      보낼 결제사. 담당자가 직접 송금하면 {@link #MANUAL}이다(Q43)
 * @param providerTxnId 성공했을 때의 결제사 거래 번호나 송금 거래번호
 * @param proofRef      담당자가 송금한 환불이 성공했을 때의 증빙. 결제사로 환불했으면 {@code null}
 * @param sendBlocked   반영하지 못한 차지백이나 강제 취소가 있는 수납이라 결제사에 보내지 않는가
 */
@TlaVariable("R07.rf")
public record Refund(RefundId id, ReceiptId receiptId, CustomerId customerId, Money amount, RefundStatus status,
        String provider, String requestKey, String providerTxnId, ApprovalId approvalId, String reason,
        Instant requestedAt, Instant dispatchedAt, Instant resolvedAt, String failureReason, String proofRef,
        boolean sendBlocked) {

    /** 결제사를 거치지 않은 수납이라 담당자가 직접 송금하는 환불. 자동으로 보내거나 조회하지 않는다. */
    static final String MANUAL = "MANUAL_TRANSFER";

    boolean manual() {
        return provider.equals(MANUAL);
    }
}
