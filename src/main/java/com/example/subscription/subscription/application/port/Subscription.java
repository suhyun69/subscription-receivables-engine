package com.example.subscription.subscription.application.port;

import java.time.LocalDate;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.SubscriptionId;

/**
 * 구독.
 *
 * @param anchorDay        청구 기준일(1~31). 그 달에 없으면 말일이다
 * @param nextCycleNumber  다음에 확정할 회차 번호
 * @param nextServiceStart 다음에 확정할 회차가 시작하는 날
 */
public record Subscription(SubscriptionId id, CustomerId customerId, SubscriptionStatus status, LocalDate joinedOn,
        int anchorDay, int nextCycleNumber, LocalDate nextServiceStart, long version) {
}
