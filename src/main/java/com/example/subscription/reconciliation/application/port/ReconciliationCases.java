package com.example.subscription.reconciliation.application.port;

import java.util.Set;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.finance.application.port.OperationContext;

/** 다른 모듈의 거래에 참여해 차이 건을 등록한다. 예: 실패로 확정한 결제가 성공으로 밝혀졌을 때(Q03). */
public interface ReconciliationCases {

    /**
     * @param internalType     내부 대상의 종류. 예: {@code PaymentAttempt}
     * @param amountDifference 금액 차이가 없거나 모르면 {@code null}
     */
    CaseId open(OperationContext context, Set<DifferenceCategory> categories, String internalType, UUID internalId,
            Money amountDifference, String detail);
}
