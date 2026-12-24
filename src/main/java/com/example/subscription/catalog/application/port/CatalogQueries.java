package com.example.subscription.catalog.application.port;

import java.time.LocalDate;
import java.util.Optional;

import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.finance.application.port.OperationContext;

/** 발행된 요금제와 정책의 조회. 발행된 버전은 바뀌지 않으므로 락 없이 읽는다. */
public interface CatalogQueries {

    PlanVersion planVersion(PlanVersionId id);

    /** 그 날짜에 신규 가입자에게 파는 버전. 판매 중이 아니면 비어 있다. */
    Optional<PlanVersion> versionOnSale(PlanId planId, LocalDate date);

    /**
     * 판매 상태를 공유로 잠그고 확인한다. 구독을 시작하는 거래 안에서 부른다(R01-01).
     * 거래가 끝날 때까지 판매가 중지되지 않는다.
     */
    void requireOnSale(OperationContext context, PlanVersionId id);

    BillingPolicy billingPolicy(PolicyVersionId id);

    DiscountPolicy discountPolicy(PolicyVersionId id);

    DunningPolicy dunningPolicy(PolicyVersionId id);
}
