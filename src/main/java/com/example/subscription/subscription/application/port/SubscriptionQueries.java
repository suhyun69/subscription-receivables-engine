package com.example.subscription.subscription.application.port;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.SubscriptionId;

/** 구독의 조회. 금액을 정하는 처리는 고객 락을 잡은 거래 안에서 읽는다. */
public interface SubscriptionQueries {

    Subscription get(SubscriptionId id);

    /** 그 날짜에 유효한 계약 조건. */
    SubscriptionTerm termOn(SubscriptionId id, LocalDate date);

    List<Subscription> findByCustomer(CustomerId customerId);

    /** 다음 회차가 그 날짜까지 시작하는 이용 중인 구독. 보류된 변경 때문에 확정할 수 없는 것은 뺀다(Q32). 오래된 것부터 돌려준다. */
    List<Subscription> findDueForBilling(LocalDate date, int limit);

    /** 그 날짜까지 적용해야 하는데 예약이나 보류로 남은 변경이 있는가(Q16, Q32). */
    boolean hasUnappliedChange(SubscriptionId id, LocalDate date);
}
