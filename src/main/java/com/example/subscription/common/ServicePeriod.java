package com.example.subscription.common;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/** 이용기간. 시작일은 포함하고 종료일은 포함하지 않는다. 다음 회차는 {@code end}에 시작한다. */
public record ServicePeriod(LocalDate start, LocalDate end) {

    public ServicePeriod {
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("이용기간의 끝은 시작보다 뒤여야 한다: " + start + "~" + end);
        }
    }

    public long days() {
        return ChronoUnit.DAYS.between(start, end);
    }

    public boolean contains(LocalDate date) {
        return !date.isBefore(start) && date.isBefore(end);
    }
}
