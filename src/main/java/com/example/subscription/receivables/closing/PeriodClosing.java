package com.example.subscription.receivables.closing;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 월 마감(R08-04, Q24). 마감한 달은 다시 열 수 없다. */
@Component
class PeriodClosing {

    private static final UUID GATE = new UUID(0, 1);

    private final Operations operations;
    private final DatabasePostingCalendar calendar;
    private final JdbcClient jdbc;

    PeriodClosing(Operations operations, DatabasePostingCalendar calendar, JdbcClient jdbc) {
        this.operations = operations;
        this.calendar = calendar;
        this.jdbc = jdbc;
    }

    record ClosedPeriod(LocalDate periodStart, LocalDate periodEnd, String closedBy, Instant closedAt) {
    }

    /**
     * 끝난 달을 마감한다. 첫 마감은 그 달까지의 모든 날짜를 닫고, 그다음부터는 한 달씩 이어서만 한다.
     *
     * <p>실행기가 공유로 잡은 마감 상태를 배타로 올린다. 두 사람이 동시에 마감하면 교착이 되어 한쪽이 처음부터
     * 다시 하고, 이미 마감된 것을 보고 거부된다.
     */
    @TlaAction("R08.Close")
    ClosedPeriod close(YearMonth month, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        if (month == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "마감할 달을 적어야 한다");
        }
        LocalDate end = month.atEndOfMonth();
        var command = new OperationCommand(OperationType.CLOSE_PERIOD, requestKey, Map.of("month", month.toString()),
                actor, null, null, reason);
        return operations.execute(command, ClosedPeriod.class, context -> {
            LocalDate closedThrough = calendar.lockForClosing();
            if (!end.isBefore(context.today())) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "끝나지 않은 달은 마감할 수 없다: " + month);
            }
            if (!end.isAfter(closedThrough)) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이미 마감됐다: " + month);
            }
            boolean first = jdbc.sql("SELECT NOT EXISTS (SELECT 1 FROM close_periods)").query(Boolean.class).single();
            if (!first && !closedThrough.plusDays(1).equals(month.atDay(1))) {
                throw new BusinessException(ErrorCode.INVALID_STATE,
                        "앞선 달부터 마감해야 한다: " + YearMonth.from(closedThrough.plusDays(1)));
            }
            var closed = new ClosedPeriod(month.atDay(1), end, actor.id(), context.recordedAt());
            jdbc.sql("""
                    INSERT INTO close_periods (period_start, period_end, closed_by, closed_at, operation_id)
                    VALUES (?, ?, ?, ?, ?)""")
                    .params(closed.periodStart(), end, closed.closedBy(), SqlTime.toSql(closed.closedAt()),
                            context.id().value())
                    .update();
            calendar.closeThrough(end);
            context.audit(new AuditEntry("PERIOD_CLOSED", "PostingGate", GATE, Map.of("closedThrough", closedThrough),
                    Map.of("closedThrough", end), context.today()));
            return closed;
        });
    }

    /** 마감한 달. 최근 것부터다. */
    List<ClosedPeriod> closedPeriods() {
        return jdbc.sql("SELECT period_start, period_end, closed_by, closed_at FROM close_periods ORDER BY period_start DESC")
                .query((row, n) -> new ClosedPeriod(row.getObject("period_start", LocalDate.class),
                        row.getObject("period_end", LocalDate.class), row.getString("closed_by"),
                        SqlTime.get(row, "closed_at")))
                .list();
    }
}
