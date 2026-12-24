package com.example.subscription.reconciliation.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;

/**
 * 차이 건(R09-02, R09-03).
 *
 * @param externalTransactionId 외부 거래를 비교하다 찾은 것이 아니면 {@code null}
 * @param internalType          비교한 내부 대상의 종류. 내부에 없으면 {@code null}
 * @param amountDifference      외부 금액 - 내부 금액. 차이가 없거나 모르면 {@code null}
 */
public record ReconciliationCase(CaseId id, List<DifferenceCategory> categories, UUID externalTransactionId,
        String internalType, UUID internalId, Money amountDifference, String detail, Status status, String owner,
        String cause, String resolution, Instant openedAt, Instant closedAt) {

    public enum Status { OPEN, INVESTIGATING, CLOSED }
}
