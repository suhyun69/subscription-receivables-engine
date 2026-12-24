package com.example.subscription.finance.application.port;

import java.time.LocalDate;

/**
 * 거래 전체와 따로 정한 기록 하나의 날짜. 충당은 거래한 날이 아니라 입금일과 채권 발생일로 귀속일을 정한다(Q50, Q53).
 *
 * @param occurredOn  귀속해야 할 날
 * @param postingDate 실제로 귀속되는 날. {@code occurredOn}이 마감됐으면 다음 열린 날짜다(Q24)
 */
public record PostingDates(LocalDate occurredOn, LocalDate postingDate) {

    /** 거래의 날짜를 그대로 쓴다. */
    public static PostingDates of(OperationContext context) {
        return new PostingDates(context.occurredOn(), context.postingDate());
    }
}
