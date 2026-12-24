package com.example.subscription.reporting.application;

import java.time.LocalDate;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.subscription.application.port.SubscriptionStatus;

/**
 * 채권 목록의 조건(R10-01). {@code null}인 조건은 보지 않고, 나머지를 모두 만족해야 한다. 기간은 양 끝을 포함한다.
 *
 * @param subscriptionStatus 지금의 구독 상태
 * @param serviceFrom        이용 시작일
 * @param paidBy             유효한 충당이 남아 있는 수납의 수단
 * @param hasPaymentMethod   고객이 지금 쓰는 결제수단이 등록돼 있는가
 * @param disputed           지금 이의 제기 중인가
 */
public record ReceivableFilter(CustomerId customerId, SubscriptionId subscriptionId, SubscriptionStatus subscriptionStatus,
        Integer cycleNumber, LocalDate serviceFrom, LocalDate serviceTo, LocalDate dueFrom, LocalDate dueTo,
        CollectionState state, Boolean overdue, NewReceipt.Method paidBy, Boolean hasPaymentMethod, Boolean disputed) {

    /** 지금 값만 저장돼 있어 과거의 값을 알 수 없는 조건이 있는가. */
    boolean dependsOnPresent() {
        return subscriptionStatus != null || hasPaymentMethod != null || disputed != null;
    }
}
