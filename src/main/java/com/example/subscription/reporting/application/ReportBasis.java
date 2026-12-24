package com.example.subscription.reporting.application;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 조회의 기준.
 *
 * @param asOfDate 이 날짜까지 귀속된 기록만. 연체도 이 날짜로 판단한다
 * @param knownAt  이 시각까지 저장된 기록만. 현재 잔액이면 {@code null}이고, 그 답은 다시 조회하면 바뀔 수 있다
 */
public record ReportBasis(LocalDate asOfDate, Instant knownAt) {

    boolean past() {
        return knownAt != null;
    }
}
