package com.example.subscription.common;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import org.springframework.stereotype.Component;

/** 시각과 영업일. 날짜의 경계는 서울 0시다(Q08). 현재 시각은 이 타입으로만 얻는다. */
@Component
public class BusinessTime {

    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final Clock clock;

    public BusinessTime(Clock clock) {
        this.clock = clock;
    }

    /** DB가 저장하는 마이크로초까지만 쓴다. */
    public Instant now() {
        return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    public LocalDate today() {
        return dateOf(now());
    }

    public static LocalDate dateOf(Instant instant) {
        return instant.atZone(ZONE).toLocalDate();
    }
}
