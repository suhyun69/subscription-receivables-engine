package com.example.subscription.common;

import java.time.LocalDate;
import java.util.NavigableMap;

/** 귀속일별 증감으로 구하는 날마다의 잔액. */
public final class DailyBalance {

    private DailyBalance() {
    }

    /**
     * 그날부터 {@code today}까지 모든 날의 잔액이 {@code amount} 이상인 가장 이른 날. 잔액은 기록이 있는 날에만 바뀌므로
     * 기록이 있는 날 가운데 하나다. 그런 날이 없으면 {@code today}다.
     *
     * @param changes 귀속일별 증감의 합. {@code today}보다 뒤의 것은 보지 않는다
     */
    public static LocalDate coveredSince(NavigableMap<LocalDate, Money> changes, Money amount, LocalDate today) {
        var known = changes.headMap(today, true);
        Money balance = known.values().stream().reduce(Money.ZERO, Money::plus);
        LocalDate first = today;
        // 오늘부터 거슬러 올라가며 잔액이 모자란 날을 만나면 그 다음 기록부터다.
        for (var change : known.descendingMap().entrySet()) {
            if (balance.compareTo(amount) < 0) {
                break;
            }
            first = change.getKey();
            balance = balance.minus(change.getValue());
        }
        return first;
    }
}
