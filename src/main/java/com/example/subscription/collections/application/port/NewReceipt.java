package com.example.subscription.collections.application.port;

import java.time.Instant;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;

/**
 * 확인된 입금이나 결제(R05-01, R05-02).
 *
 * @param customerId    입금자를 모르면 {@code null}
 * @param source        거래를 알려 준 곳. 예: 결제사나 은행의 코드
 * @param sourceAccount 상점 번호나 입금 계좌
 * @param externalTxnId 외부 거래 번호. 앞의 둘과 함께 같은 거래인지 구분한다(R03-05)
 * @param proofRef      증빙
 */
public record NewReceipt(CustomerId customerId, Method method, String source, String sourceAccount,
        String externalTxnId, String payerName, String proofRef, Instant receivedAt, Money amount) {

    public enum Method { CARD, BANK_TRANSFER, OTHER }

    public NewReceipt {
        if (!amount.positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "수납 금액은 0보다 커야 한다");
        }
    }
}
