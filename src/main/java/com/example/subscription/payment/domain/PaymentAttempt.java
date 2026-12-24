package com.example.subscription.payment.domain;

import java.time.Instant;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PaymentMethodId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.payment.application.port.FailureClass;

/**
 * 출금 요청 한 건. 금액, 결제수단, 요청 번호는 만든 뒤에 바뀌지 않는다. 다시 보내도 같은 요청이다.
 *
 * @param dispatchedAt 마지막으로 보내기로 저장한 시각. 보내지 않았으면 {@code null}
 */
public record PaymentAttempt(AttemptId id, ReceivableId receivableId, CustomerId customerId, int attemptNo, Money amount,
        String provider, PaymentMethodId paymentMethodId, String requestKey,
        @TlaVariable({"R03.st", "R04.st"}) AttemptStatus status, FailureClass failureClass, String providerTxnId,
        ReceiptId receiptId, Instant preparedAt, Instant dispatchedAt, Instant resolvedAt) {

    /** 보냈거나 보냈을 수 있는데 결과를 모른다. */
    public boolean awaitingResult() {
        return status == AttemptStatus.DISPATCHING || status == AttemptStatus.UNKNOWN;
    }

    public PaymentAttempt cancelled(Instant at) {
        return with(AttemptStatus.CANCELLED_UNSENT, null, null, null, null, at);
    }

    public PaymentAttempt dispatching(Instant at) {
        return with(AttemptStatus.DISPATCHING, null, null, null, at, null);
    }

    public PaymentAttempt unknown() {
        return with(AttemptStatus.UNKNOWN, null, null, null, dispatchedAt, null);
    }

    public PaymentAttempt sentAgain(Instant at) {
        return with(AttemptStatus.UNKNOWN, null, null, null, at, null);
    }

    public PaymentAttempt succeeded(String txnId, ReceiptId receipt, Instant at) {
        // 보낸 기록이 없는 결제가 확인되는 것은 백업에서 복원했을 때다.
        return with(AttemptStatus.SUCCEEDED, null, txnId, receipt, dispatchedAt == null ? at : dispatchedAt, at);
    }

    public PaymentAttempt failed(FailureClass failure, Instant at) {
        return with(AttemptStatus.FAILED, failure, null, null, dispatchedAt, at);
    }

    private PaymentAttempt with(AttemptStatus changed, FailureClass failure, String txnId, ReceiptId receipt, Instant dispatched,
            Instant resolved) {
        return new PaymentAttempt(id, receivableId, customerId, attemptNo, amount, provider, paymentMethodId, requestKey,
                changed, failure, txnId, receipt, preparedAt, dispatched, resolved);
    }
}
