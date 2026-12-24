package com.example.subscription.reporting.application;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.reporting.application.ReceivableReport.Page;
import com.example.subscription.reporting.application.ReceivableReport.Row;
import com.example.subscription.reporting.application.ReceivableReport.Summary;
import com.example.subscription.reporting.application.ReceivableReportStore.Position;
import org.springframework.stereotype.Service;

/** 운영자의 채권 목록과 합계(R10-01, R10-02). 여러 고객을 함께 보므로 고객지원 담당자는 쓰지 않는다. */
@Service
public class ReceivableReportService {

    static final int MAX_LIMIT = 200;

    private final ReceivableReportStore store;
    private final SnapshotReader reader;

    ReceivableReportService(ReceivableReportStore store, SnapshotReader reader) {
        this.store = store;
        this.reader = reader;
    }

    /**
     * @param asOfDate {@code knownAt}과 함께 비우면 현재 잔액이다
     * @param cursor   앞 쪽의 {@code nextCursor}. 처음이면 {@code null}
     */
    public Page list(ReceivableFilter filter, LocalDate asOfDate, Instant knownAt, String cursor, int limit, Actor actor) {
        requireReader(actor);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "한 쪽은 1건부터 " + MAX_LIMIT + "건까지다");
        }
        Position after = cursor == null ? null : position(cursor);
        ReportBasis basis = reader.basis(asOfDate, knownAt);
        if (basis.past() && filter.dependsOnPresent()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "구독 상태, 결제수단 등록, 이의 제기 조건은 현재 목록에서만 쓸 수 있다");
        }
        return reader.read(basis, filter.customerId(), () -> {
            List<Row> found = store.rows(basis, filter, after, limit + 1);
            List<Row> items = found.size() > limit ? found.subList(0, limit) : found;
            return new Page(basis, items, store.totals(basis, filter), found.size() > limit ? cursor(items.getLast()) : null);
        });
    }

    /** @param customerId 전체 고객이면 {@code null} */
    public Summary summary(CustomerId customerId, LocalDate asOfDate, Instant knownAt, Actor actor) {
        requireReader(actor);
        ReportBasis basis = reader.basis(asOfDate, knownAt);
        var filter = new ReceivableFilter(customerId, null, null, null, null, null, null, null, null, null, null, null, null);
        return reader.read(basis, customerId, () -> new Summary(basis, customerId == null ? null : customerId.value(),
                store.totals(basis, filter), store.receiptTotals(basis, customerId)));
    }

    private static void requireReader(Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR, Role.APPROVER);
    }

    private static String cursor(Row last) {
        return last.dueDate() + "_" + last.receivableId();
    }

    private static Position position(String cursor) {
        try {
            String[] parts = cursor.split("_", 2);
            return new Position(LocalDate.parse(parts[0]), UUID.fromString(parts[1]));
        } catch (DateTimeException | IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "다음 쪽의 위치가 올바르지 않다");
        }
    }
}
