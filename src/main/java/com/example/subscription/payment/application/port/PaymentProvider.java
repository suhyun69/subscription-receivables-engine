package com.example.subscription.payment.application.port;

import java.time.Instant;

import com.example.subscription.common.Money;

/**
 * 결제사(A06). DB 트랜잭션 안에서 부르지 않는다.
 *
 * <p>실제 결제사는 같은 요청 번호를 한 번만 처리하고, 요청 번호로 결과를 조회할 수 있어야 한다.
 * 응답이 없거나 해석할 수 없으면 예외가 아니라 {@link Result.Unknown}을 돌려준다.
 */
public interface PaymentProvider {

    /** 결제사의 코드. 시도와 수납에 저장한다. */
    String code();

    /** 상점 번호. 수납의 {@code sourceAccount}가 된다. */
    String merchantId();

    Result charge(ChargeRequest request);

    /** 요청 번호로 결과를 조회한다. 결제사가 그런 요청을 받은 적이 없다고 확인하면 {@link Result.NotReceived}다. */
    Result findCharge(String requestKey);

    Result refund(RefundRequest request);

    Result findRefund(String requestKey);

    /** @param requestKey 같은 시도를 다시 보낼 때 바뀌지 않는다 */
    record ChargeRequest(String requestKey, String methodToken, Money amount) {
    }

    /** @param originalTxnId 환불할 결제의 거래 번호 */
    record RefundRequest(String requestKey, String originalTxnId, Money amount) {
    }

    sealed interface Result {

        record Succeeded(String txnId, Money amount, Instant occurredAt) implements Result {
        }

        /** 결제사가 승인하지 않았고 앞으로도 승인하지 않는다고 확인했다. */
        record Declined(FailureClass failure, String message) implements Result {
        }

        /** 결제사가 받은 적이 없다고 확인했다. 조회에서만 나온다. 같은 요청 번호로 다시 보낼 수 있다. */
        record NotReceived() implements Result {
        }

        /** 승인됐는지 알 수 없다. 실패로 처리하면 안 된다(R04-01). */
        record Unknown(String detail) implements Result {
        }
    }
}
