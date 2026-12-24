package com.example.subscription.receivables.application.port;

import java.time.LocalDate;

import com.example.subscription.finance.application.port.OperationContext;

/** 마감과 귀속일(R08-04, Q24). */
public interface PostingCalendar {

    /**
     * 그 날짜에 일어난 거래의 귀속일. 마감됐으면 다음 열린 날짜다.
     *
     * <p>마감 상태를 공유로 잠근다. 부른 트랜잭션이 끝날 때까지 새로 마감할 수 없다.
     * 거래 실행기와, 충당의 귀속일을 따로 정하는 채권 원장만 부른다. 다른 곳에서는 {@link OperationContext#postingDate}를 쓴다.
     */
    LocalDate lockPostingDate(LocalDate occurredOn);
}
