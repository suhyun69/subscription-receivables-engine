package com.example.subscription.reconciliation.application;

import java.time.Instant;
import java.util.UUID;

import com.example.subscription.common.Money;

/**
 * 결제사나 은행의 자료에서 확인한 거래. 수납이나 채권을 만들지 않는다.
 *
 * @param result 아직 비교하지 못했으면 {@code null}
 */
public record ExternalTransaction(UUID id, NewTransaction content, Result result, String registeredBy, Instant registeredAt) {

    /**
     * 등록할 내용. 앞의 네 값이 같으면 같은 거래다.
     *
     * @param source        결제사나 은행의 코드. 수납과 비교하므로 수납에 적은 것과 같아야 한다
     * @param account       상점 번호나 입금 계좌
     * @param externalTxnId 외부 거래 번호
     */
    public record NewTransaction(String source, String account, String externalTxnId, Type type, Money amount,
            Instant occurredAt) {
    }

    public enum Type { CARD_PAYMENT, BANK_DEPOSIT, REFUND, CHARGEBACK, PROVIDER_SETTLEMENT, PROVIDER_FEE }

    /** 비교한 결과(R09-01). {@code NOT_CUSTOMER_MONEY}는 고객의 수납과 비교하지 않는 정산금과 수수료다(R09-04). */
    public enum Result { MATCHED, DIFFERENT, NOT_CUSTOMER_MONEY }
}
