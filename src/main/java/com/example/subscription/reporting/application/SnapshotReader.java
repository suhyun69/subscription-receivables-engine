package com.example.subscription.reporting.application;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.function.Supplier;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.finance.application.port.Operations;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** 한 응답에 넣을 자료를 모두 같은 시점에서 읽는다. */
@Component
class SnapshotReader {

    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final TransactionTemplate snapshot;
    private final Operations operations;
    private final BusinessTime time;

    SnapshotReader(PlatformTransactionManager transactionManager, Operations operations, BusinessTime time) {
        this.snapshot = new TransactionTemplate(transactionManager);
        this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.snapshot.setReadOnly(true);
        this.operations = operations;
        this.time = time;
    }

    /**
     * 둘 다 없으면 현재다. 기준일만 있으면 "지금 아는 그날", 저장 시각만 있으면 "그때 알던 그날"이다(Q24).
     * 오지 않은 날짜나 시각의 답은 나중에 바뀌므로 거부한다.
     */
    ReportBasis basis(LocalDate asOfDate, Instant knownAt) {
        Instant now = time.now();
        LocalDate today = BusinessTime.dateOf(now);
        if (asOfDate == null && knownAt == null) {
            return new ReportBasis(today, null);
        }
        // 드라이버는 나노초를 반올림한다. 그날의 끝이 다음 날 0시가 되지 않게 버린다.
        Instant known = knownAt == null ? now : knownAt.truncatedTo(ChronoUnit.MICROS);
        LocalDate date = asOfDate == null ? BusinessTime.dateOf(known) : asOfDate;
        if (date.isAfter(today) || known.isAfter(now)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "오지 않은 날짜나 시각은 조회할 수 없다");
        }
        return new ReportBasis(date, known);
    }

    <T> T readCurrent(Supplier<T> query) {
        return snapshot.execute(status -> query.get());
    }

    /**
     * 과거면 진행 중인 거래가 끝나기를 기다린 뒤에 읽는다. 그래야 한 번 답한 값이 바뀌지 않는다(R08-03).
     *
     * @param customerId 고객 하나만 읽으면 그 고객, 여러 고객이면 {@code null}
     */
    <T> T read(ReportBasis basis, CustomerId customerId, Supplier<T> query) {
        if (basis.past()) {
            await(customerId);
        }
        return readCurrent(query);
    }

    private void await(CustomerId customerId) {
        try {
            if (customerId == null) {
                operations.awaitAllInProgress();
            } else {
                operations.awaitInProgress(customerId);
            }
        } catch (DataAccessException e) {
            // 스프링은 락 대기 시간 초과를 따로 분류하지 않아 PostgreSQL의 코드로 알아본다.
            if (!(e.getMostSpecificCause() instanceof SQLException cause) || !LOCK_NOT_AVAILABLE.equals(cause.getSQLState())) {
                throw e;
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "진행 중인 거래가 끝나지 않아 답할 수 없다. 잠시 뒤 다시 조회한다", e);
        }
    }
}
