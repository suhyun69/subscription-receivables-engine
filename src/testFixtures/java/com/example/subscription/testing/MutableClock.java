package com.example.subscription.testing;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;

import com.example.subscription.common.BusinessTime;

/** 멈춰 있는 시계. 테스트가 직접 움직인다. 처음 시각은 2026년 3월 2일 10시(서울)다. */
public final class MutableClock extends Clock {

    private static final Instant START = Instant.parse("2026-03-02T01:00:00Z");

    private final AtomicReference<Instant> now = new AtomicReference<>(START);

    public void reset() {
        now.set(START);
    }

    public void advance(Duration amount) {
        now.updateAndGet(instant -> instant.plus(amount));
    }

    /** 그 날짜의 오전 10시(서울)로 옮긴다. */
    public void moveTo(LocalDate date) {
        now.set(date.atTime(10, 0).atZone(BusinessTime.ZONE).toInstant());
    }

    @Override
    public Instant instant() {
        return now.get();
    }

    @Override
    public ZoneId getZone() {
        return BusinessTime.ZONE;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return Clock.fixed(instant(), zone);
    }
}
