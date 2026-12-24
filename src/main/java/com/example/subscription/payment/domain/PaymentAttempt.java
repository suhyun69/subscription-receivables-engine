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
 * @param paymentMethodId 결제수단. 복원으로 사라진 결제를 다시 등록했으면 알 수 없어 {@code null}
 * @param dispatchedAt 마지막으로 보내기로 저장한 시각. 보내지 않았으면 {@code null}
 */
public record PaymentAttempt(AttemptId id, ReceivableId receivableId, CustomerId customerId, int attemptNo, AttemptKind kind,
        Money amount, String provider, PaymentMethodId paymentMethodId, String requestKey,
        @TlaVariable({"R03.st", "R04.st"}) AttemptStatus status, FailureClass failureClass, String providerTxnId,
        ReceiptId receiptId, Instant preparedAt, Instant dispatchedAt, Instant resolvedAt) {

    /**
     * 복원으로 사라진 결제를 결제사가 승인했다고 확인했다(Q48). 보낸 시각은 승인된 시각으로 본다.
     *
     * @param requestKey 사라진 시도의 요청 번호
     */
    public static PaymentAttempt recovered(ReceivableId receivableId, CustomerId customerId, int attemptNo, String provider,
            String requestKey, Money amount, String txnId, ReceiptId receipt, Instant approvedAt, Instant at) {
        return new PaymentAttempt(AttemptId.newId(), receivableId, customerId, attemptNo, AttemptKind.RECOVERED, amount, provider,
                null, requestKey, AttemptStatus.SUCCEEDED, null, txnId, receipt, approvedAt, approvedAt, at);
    }

    /** 고객이 직접 낸 결제인가. 자동결제의 횟수와 일정에 영향을 주지 않는다(Q47). */
    public boolean direct() {
        return kind == AttemptKind.DIRECT;
    }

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
        return new PaymentAttempt(id, receivableId, customerId, attemptNo, kind, amount, provider, paymentMethodId,
                requestKey, changed, failure, txnId, receipt, preparedAt, dispatched, resolved);
    }
}
