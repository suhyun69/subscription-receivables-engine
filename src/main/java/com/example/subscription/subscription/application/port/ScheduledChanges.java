package com.example.subscription.subscription.application.port;

import java.time.LocalDate;

import com.example.subscription.common.id.SubscriptionId;

/** 예약 변경의 적용. */
public interface ScheduledChanges {

    /**
     * 그 날짜까지의 예약 변경을 해지, 정지, 요금제·기준일 순서로 적용한다(Q16). 변경마다 거래 하나다.
     * 확인한 예상 결과와 달라진 변경은 보류하고 멈춘다(Q30). 보류된 변경은 다시 확인받을 때까지 적용하지 않는다(Q36). 회차를 확정하기 직전에 부른다.
     */
    void applyDue(SubscriptionId id, LocalDate date);

    /**
     * 일시정지나 이용정지 중인 구독 가운데 해지할 날이 된 것을 해지한다. {@link SubscriptionQueries#findDueForBilling}은
     * 이용 중인 구독만 돌려주므로, 회차를 확정하는 작업이 매번 이것도 부른다. 한 구독이 실패해도 나머지는 계속한다.
     */
    void applyCancellationsWithoutBilling(int limit);
}
