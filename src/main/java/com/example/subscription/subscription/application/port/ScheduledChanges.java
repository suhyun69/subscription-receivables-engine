package com.example.subscription.subscription.application.port;

import java.time.LocalDate;

import com.example.subscription.common.id.SubscriptionId;

/** 예약 변경의 적용. */
public interface ScheduledChanges {

    /**
     * 그 날짜까지의 예약 변경을 해지, 정지, 요금제·기준일 순서로 적용한다(Q16). 변경마다 거래 하나다.
     * 확인한 예상 결과와 달라진 변경은 보류하고 멈춘다(Q30). 회차를 확정하기 직전에 부른다.
     */
    void applyDue(SubscriptionId id, LocalDate date);
}
