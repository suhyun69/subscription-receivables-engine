package com.example.subscription.billing.application.port;

import java.time.LocalDate;

import com.example.subscription.common.ServicePeriod;

/**
 * 회차의 날짜.
 *
 * @param stub      기준일 변경으로 생긴 보정 회차인가(Q13)
 * @param reference 일할 계산의 분모가 되는 한 달. 보정 회차가 아니면 {@code period}와 같다
 */
public record CyclePlan(int cycleNumber, ServicePeriod period, ServicePeriod reference, boolean stub,
        LocalDate billingDate, LocalDate dueDate, LocalDate collectionDate) {
}
