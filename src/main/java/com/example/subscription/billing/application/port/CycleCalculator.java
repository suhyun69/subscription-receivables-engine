package com.example.subscription.billing.application.port;

import java.time.LocalDate;

import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.PlanVersion;

/** 날짜와 금액의 계산. 저장된 값을 바꾸지 않고, 같은 입력이면 결과가 같다(R02-06). */
public interface CycleCalculator {

    /** 청구 기준일로 회차의 날짜를 정한다(R02-02, Q13). */
    CyclePlan plan(int cycleNumber, LocalDate serviceStart, int anchorDay, BillingPolicy policy);

    /**
     * 회차의 금액을 계산한다(R02-04, R02-06, R02-07).
     *
     * @param discount        할인이 없으면 {@code null}
     * @param discountOrdinal 할인에서 몇 번째 회차인가(1부터)
     */
    PricedCharge price(PlanVersion plan, DiscountPolicy discount, int discountOrdinal, CyclePlan cycle);

    /**
     * 즉시 업그레이드의 차액을 남은 일수로 계산한다(Q12). 차액이 없거나 더 싸지면 거부한다.
     *
     * @param from 새 요금제가 적용되는 날
     */
    PricedCharge upgradeDifference(PlanVersion current, PlanVersion target, DiscountPolicy discount,
            int discountOrdinal, CyclePlan cycle, LocalDate from);
}
