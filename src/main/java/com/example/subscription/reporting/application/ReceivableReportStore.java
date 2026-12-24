package com.example.subscription.reporting.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.reporting.application.ReceivableReport.ReceiptTotals;
import com.example.subscription.reporting.application.ReceivableReport.Row;
import com.example.subscription.reporting.application.ReceivableReport.Totals;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 채권과 수납의 목록과 합계를 읽는다. 현재는 저장된 잔액을, 과거는 그때까지의 변동 기록을 더한다. */
@Repository
class ReceivableReportStore {

    /** 목록의 순서. 납부기한이 오래된 것부터다. */
    record Position(LocalDate dueDate, UUID id) {
    }

    private static final String CURRENT_AMOUNTS = """
            SELECT r.id, r.cycle_id, r.subscription_id, r.customer_id, r.zero_charge, r.disputed, r.due_date,
                   coalesce(o.amount, 0) AS original, r.principal, r.allocated, r.written_off, r.balance
            FROM receivables r
            LEFT JOIN receivable_movements o ON o.receivable_id = r.id AND o.kind = 'ORIGIN'""";

    /** 기록이 없는 0원 회차는 확정한 날부터 있다. 납부기한은 기준 시점 뒤에 처음 늦추기 전의 값이다. */
    private static final String PAST_AMOUNTS = """
            SELECT r.id, r.cycle_id, r.subscription_id, r.customer_id, r.zero_charge, NULL::boolean AS disputed,
                   coalesce((SELECT (l.before_value ->> 'dueDate')::date FROM audit_logs l
                             WHERE l.entity_type = 'Receivable' AND l.entity_id = r.id
                               AND l.action = 'RECEIVABLE_DUE_DATE_EXTENDED'
                               AND (l.recorded_at > :knownAt OR l.effective_date > :asOf)
                             ORDER BY l.recorded_at LIMIT 1), r.due_date) AS due_date,
                   m.original, m.balance + m.allocated + m.written_off AS principal, m.allocated, m.written_off, m.balance
            FROM receivables r
            JOIN billing_cycles z ON z.id = r.cycle_id
            CROSS JOIN LATERAL (
                SELECT count(*) AS entries,
                       coalesce(sum(amount) FILTER (WHERE kind = 'ORIGIN'), 0)::bigint AS original,
                       coalesce(-sum(amount) FILTER (WHERE kind IN ('ALLOCATE', 'UNALLOCATE')), 0)::bigint AS allocated,
                       coalesce(-sum(amount) FILTER (WHERE kind IN ('WRITE_OFF', 'REVERSE_WRITE_OFF')), 0)::bigint AS written_off,
                       coalesce(sum(amount), 0)::bigint AS balance
                FROM receivable_movements
                WHERE receivable_id = r.id AND posting_date <= :asOf AND recorded_at <= :knownAt) m
            WHERE m.entries > 0 OR (r.zero_charge AND r.opened_at <= :knownAt AND z.finalized_on <= :asOf)""";

    /** 상태를 정하는 순서는 {@code Receivable.state()}와 같다. */
    private static final String ROWS = """
            SELECT a.*, c.cycle_number, c.service_start, c.service_end, s.status AS subscription_status,
                   a.balance > 0 AND a.due_date < :asOf AS overdue,
                   CASE WHEN a.balance > 0 AND a.allocated > 0 THEN 'PARTIALLY_PAID'
                        WHEN a.balance > 0 THEN 'OPEN'
                        WHEN a.written_off > 0 THEN 'CLOSED_WRITTEN_OFF'
                        WHEN a.principal > 0 THEN 'PAID'
                        WHEN a.zero_charge THEN 'ZERO_CHARGE'
                        ELSE 'CLOSED_ADJUSTED' END AS state
            FROM (%s) a
            JOIN billing_cycles c ON c.id = a.cycle_id
            JOIN subscriptions s ON s.id = a.subscription_id""";

    private final JdbcClient jdbc;

    ReceivableReportStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @param after 이 채권 다음부터. 처음이면 {@code null} */
    List<Row> rows(ReportBasis basis, ReceivableFilter filter, Position after, int limit) {
        var query = query(basis, filter);
        if (after != null) {
            query.and("(due_date, id) > (:afterDue, :afterId)", "afterDue", after.dueDate());
            query.params.put("afterId", after.id());
        }
        return jdbc.sql("SELECT * " + query.from + " ORDER BY due_date, id LIMIT " + limit)
                .params(query.params).query(ReceivableReportStore::row).list();
    }

    Totals totals(ReportBasis basis, ReceivableFilter filter) {
        var query = query(basis, filter);
        return jdbc.sql("""
                SELECT count(*) AS count, coalesce(sum(original), 0)::bigint AS original,
                       coalesce(sum(principal - original), 0)::bigint AS adjusted,
                       coalesce(sum(principal), 0)::bigint AS principal, coalesce(sum(allocated), 0)::bigint AS collected,
                       coalesce(sum(written_off), 0)::bigint AS written_off,
                       coalesce(sum(balance), 0)::bigint AS outstanding,
                       coalesce(sum(balance) FILTER (WHERE overdue), 0)::bigint AS overdue
                """ + query.from).params(query.params).query(Totals.class).single();
    }

    /** @param customerId 전체 고객이면 {@code null}. 과거면 그때 이 고객의 것으로 확인돼 있던 수납만 더한다 */
    ReceiptTotals receiptTotals(ReportBasis basis, CustomerId customerId) {
        var params = new HashMap<String, Object>();
        String amounts = """
                SELECT customer_id, gross, returned, allocated, reserved FROM receipts""";
        if (basis.past()) {
            bind(params, basis);
            // 변동의 부호는 환불로 묶인 금액을 뺀 "쓸 수 있는 금액" 기준이라, 반환액은 반환 기록에서 읽는다.
            amounts = """
                    SELECT CASE WHEN EXISTS (SELECT 1 FROM audit_logs l WHERE l.entity_type = 'Receipt' AND l.entity_id = p.id
                                                 AND l.action = 'RECEIPT_IDENTIFIED' AND l.recorded_at > :knownAt)
                                THEN NULL ELSE p.customer_id END AS customer_id,
                           m.gross, m.returned, m.allocated, m.gross - m.returned - m.allocated - m.available AS reserved
                    FROM receipts p
                    CROSS JOIN LATERAL (
                        SELECT coalesce(sum(v.amount) FILTER (WHERE v.kind = 'RECEIVE'), 0) AS gross,
                               coalesce(sum(t.amount), 0) AS returned,
                               coalesce(-sum(v.amount) FILTER (WHERE v.kind IN ('ALLOCATE', 'UNALLOCATE')), 0) AS allocated,
                               coalesce(sum(v.amount), 0) AS available
                        FROM receipt_movements v LEFT JOIN receipt_returns t ON t.id = v.return_id
                        WHERE v.receipt_id = p.id AND v.posting_date <= :asOf AND v.recorded_at <= :knownAt) m""";
        }
        String condition = "";
        if (customerId != null) {
            condition = " WHERE customer_id = :customerId";
            params.put("customerId", customerId.value());
        }
        return jdbc.sql("""
                SELECT coalesce(sum(gross), 0)::bigint AS received, coalesce(sum(returned), 0)::bigint AS returned,
                       coalesce(sum(allocated), 0)::bigint AS allocated,
                       coalesce(sum(gross - returned - allocated), 0)::bigint AS unallocated,
                       coalesce(sum(reserved), 0)::bigint AS reserved_for_refund,
                       coalesce(sum(gross - returned - allocated) FILTER (WHERE customer_id IS NULL), 0)::bigint AS unidentified
                FROM (""" + amounts + ") a" + condition).params(params).query(ReceiptTotals.class).single();
    }

    private static final class Query {

        private final Map<String, Object> params = new HashMap<>();
        private String from;

        void and(String condition, String name, Object value) {
            if (value != null) {
                from += " AND " + condition;
                params.put(name, value);
            }
        }
    }

    private static Query query(ReportBasis basis, ReceivableFilter filter) {
        var query = new Query();
        query.from = " FROM (" + ROWS.formatted(basis.past() ? PAST_AMOUNTS : CURRENT_AMOUNTS) + ") rows WHERE true";
        bind(query.params, basis);
        query.and("customer_id = :customerId", "customerId", filter.customerId() == null ? null : filter.customerId().value());
        query.and("subscription_id = :subscriptionId", "subscriptionId",
                filter.subscriptionId() == null ? null : filter.subscriptionId().value());
        query.and("subscription_status = :subscriptionStatus", "subscriptionStatus", name(filter.subscriptionStatus()));
        query.and("cycle_number = :cycleNumber", "cycleNumber", filter.cycleNumber());
        query.and("service_start >= :serviceFrom", "serviceFrom", filter.serviceFrom());
        query.and("service_start <= :serviceTo", "serviceTo", filter.serviceTo());
        query.and("due_date >= :dueFrom", "dueFrom", filter.dueFrom());
        query.and("due_date <= :dueTo", "dueTo", filter.dueTo());
        query.and("state = :state", "state", name(filter.state()));
        query.and("overdue = :overdue", "overdue", filter.overdue());
        query.and("disputed = :disputed", "disputed", filter.disputed());
        query.and("""
                EXISTS (SELECT 1 FROM payment_methods p WHERE p.customer_id = rows.customer_id AND p.status = 'ACTIVE')
                    = :hasPaymentMethod""", "hasPaymentMethod", filter.hasPaymentMethod());
        query.and("""
                0 < (SELECT -sum(v.amount) FROM receivable_movements v JOIN allocations l ON l.id = v.allocation_id
                     JOIN receipts p ON p.id = l.receipt_id
                     WHERE v.receivable_id = rows.id AND p.method = :paidBy%s)""".formatted(basis.past()
                        ? " AND v.posting_date <= :asOf AND v.recorded_at <= :knownAt" : ""), "paidBy", name(filter.paidBy()));
        return query;
    }

    private static void bind(Map<String, Object> params, ReportBasis basis) {
        params.put("asOf", basis.asOfDate());
        if (basis.past()) {
            params.put("knownAt", SqlTime.toSql(basis.knownAt()));
        }
    }

    private static String name(Enum<?> value) {
        return value == null ? null : value.name();
    }

    private static Row row(ResultSet row, int n) throws SQLException {
        long original = row.getLong("original");
        long principal = row.getLong("principal");
        return new Row(row.getObject("id", UUID.class), row.getObject("customer_id", UUID.class),
                row.getObject("subscription_id", UUID.class), row.getObject("cycle_id", UUID.class), row.getInt("cycle_number"),
                row.getObject("service_start", LocalDate.class), row.getObject("service_end", LocalDate.class),
                row.getObject("due_date", LocalDate.class), CollectionState.valueOf(row.getString("state")),
                row.getBoolean("overdue"), row.getObject("disputed", Boolean.class), original, principal - original, principal,
                row.getLong("allocated"), row.getLong("written_off"), row.getLong("balance"));
    }
}
