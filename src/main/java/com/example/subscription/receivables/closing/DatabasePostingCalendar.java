package com.example.subscription.receivables.closing;

import java.time.LocalDate;

import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.receivables.application.port.PostingCalendar;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 금액 거래는 마감 상태를 공유로, 마감은 배타로 잠근다. 그래서 거래가 정한 귀속일은 저장할 때까지 열려 있다. */
@Component
class DatabasePostingCalendar implements PostingCalendar {

    private final JdbcClient jdbc;

    DatabasePostingCalendar(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public LocalDate lockPostingDate(LocalDate occurredOn) {
        LocalDate closedThrough = closedThrough("FOR SHARE");
        return occurredOn.isAfter(closedThrough) ? occurredOn : closedThrough.plusDays(1);
    }

    /** 진행 중인 거래가 모두 끝날 때까지 기다린 뒤 마감 상태를 읽는다. */
    LocalDate lockForClosing() {
        return closedThrough("FOR UPDATE");
    }

    void closeThrough(LocalDate date) {
        jdbc.sql("UPDATE posting_gate SET closed_through = ? WHERE id = 1").param(date).update();
    }

    @TlaVariable("R08.closed")
    private LocalDate closedThrough(String lock) {
        return jdbc.sql("SELECT closed_through FROM posting_gate WHERE id = 1 " + lock).query(LocalDate.class).single();
    }
}
