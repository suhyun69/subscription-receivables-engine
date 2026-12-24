package com.example.subscription.integration.delivery;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.finance.application.port.EventType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 전달의 진행 상태. 업무 처리가 아니라서 거래 실행기를 지나지 않는다. */
@Repository
class DeliveryStore {

    private static final String SELECT = """
            SELECT d.*, e.type, e.aggregate_type, e.aggregate_id, e.customer_id, e.operation_id, e.occurred_at
            FROM deliveries d JOIN outbox_events e ON e.event_id = d.event_id
            """;

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final JsonMapper json;

    DeliveryStore(JdbcClient jdbc, PlatformTransactionManager transactionManager, JsonMapper json) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.json = json;
    }

    /** @param until 임대가 끝나는 시각. 다시 임대될 때마다 커지므로 누구의 임대인지도 이 값으로 안다 */
    record Lease(OutboxEvent event, Destination destination, int failures, Instant until) {
    }

    /** 보낼 때가 된 것 하나를 가져간다. 다른 프로세스가 가져간 것은 임대가 끝날 때까지 건너뛴다. */
    Optional<Lease> claim(Destination destination, Instant now, Instant until) {
        return jdbc.sql("""
                WITH due AS MATERIALIZED (
                    SELECT d.event_id FROM deliveries d JOIN outbox_events e ON e.event_id = d.event_id
                    WHERE d.destination = :destination AND d.status = 'PENDING' AND d.next_attempt_at <= :now
                      AND (d.leased_until IS NULL OR d.leased_until <= :now)
                    ORDER BY d.next_attempt_at, e.position
                    LIMIT 1 FOR UPDATE OF d SKIP LOCKED)
                UPDATE deliveries d SET leased_until = :until
                FROM due, outbox_events e
                WHERE d.event_id = due.event_id AND d.destination = :destination AND e.event_id = d.event_id
                RETURNING d.attempts, e.*""")
                .param("destination", destination.name()).param("now", SqlTime.toSql(now)).param("until", SqlTime.toSql(until))
                .query((row, number) -> new Lease(event(row), destination, row.getInt("attempts"), until)).optional();
    }

    /**
     * 전달 완료를 저장한다. 외부가 받은 것은 사실이므로 임대가 끝난 뒤에도 아직 대기 중이면 완료로 바꾼다.
     *
     * @param record 전달한 사실과 함께 저장할 것. 상태를 바꾸지 못해도 저장한다
     */
    void acknowledge(Lease lease, Instant now, Runnable record) {
        transaction.executeWithoutResult(status -> {
            record.run();
            jdbc.sql("""
                    UPDATE deliveries SET status = 'ACKED', finished_at = ?, leased_until = NULL
                    WHERE event_id = ? AND destination = ? AND status = 'PENDING'""")
                    .params(SqlTime.toSql(now), lease.event().eventId().value(), lease.destination().name()).update();
        });
    }

    /** 실패를 저장한다. 임대를 잃었으면 지금 보내고 있는 쪽의 결과를 따른다. */
    boolean fail(Lease lease, DeliveryStatus next, Instant nextAttemptAt, String reason) {
        return jdbc.sql("""
                UPDATE deliveries SET attempts = attempts + 1, status = ?, next_attempt_at = ?, last_error = ?, leased_until = NULL
                WHERE event_id = ? AND destination = ? AND status = 'PENDING' AND leased_until = ?""")
                .params(next.name(), SqlTime.toSql(nextAttemptAt), reason, lease.event().eventId().value(),
                        lease.destination().name(), SqlTime.toSql(lease.until())).update() == 1;
    }

    Optional<Delivery> find(EventId id, Destination destination) {
        return jdbc.sql(SELECT + "WHERE d.event_id = ? AND d.destination = ?").params(id.value(), destination.name())
                .query(DeliveryStore::delivery).optional();
    }

    /** 처리가 끝날 때까지 다른 처리가 바꾸지 못하게 잠그고 읽는다. */
    Optional<Delivery> lock(EventId id, Destination destination) {
        return jdbc.sql(SELECT + "WHERE d.event_id = ? AND d.destination = ? FOR UPDATE OF d")
                .params(id.value(), destination.name()).query(DeliveryStore::delivery).optional();
    }

    List<Delivery> findByStatus(DeliveryStatus status, int limit) {
        return jdbc.sql(SELECT + "WHERE d.status = ? ORDER BY e.position, d.destination LIMIT ?").params(status.name(), limit)
                .query(DeliveryStore::delivery).list();
    }

    List<Delivery> findByAggregate(UUID aggregateId, int limit) {
        return jdbc.sql(SELECT + "WHERE e.aggregate_id = ? ORDER BY e.position DESC, d.destination LIMIT ?")
                .params(aggregateId, limit).query(DeliveryStore::delivery).list();
    }

    void sendAgain(EventId id, Destination destination, Instant now) {
        jdbc.sql("UPDATE deliveries SET status = 'PENDING', attempts = 0, next_attempt_at = ? WHERE event_id = ? AND destination = ?")
                .params(SqlTime.toSql(now), id.value(), destination.name()).update();
    }

    void close(EventId id, Destination destination, String handledBy, String reason, Instant now) {
        jdbc.sql("""
                UPDATE deliveries SET status = 'HANDLED', handled_by = ?, handled_reason = ?, finished_at = ?
                WHERE event_id = ? AND destination = ?""")
                .params(handledBy, reason, SqlTime.toSql(now), id.value(), destination.name()).update();
    }

    private OutboxEvent event(ResultSet row) throws SQLException {
        return new OutboxEvent(new EventId(row.getObject("event_id", UUID.class)), row.getLong("position"),
                EventType.valueOf(row.getString("type")), row.getInt("schema_version"), row.getString("aggregate_type"),
                row.getObject("aggregate_id", UUID.class), customer(row), SqlTime.get(row, "occurred_at"),
                new OperationId(row.getObject("operation_id", UUID.class)), json.readTree(row.getString("payload")));
    }

    private static Delivery delivery(ResultSet row, int number) throws SQLException {
        return new Delivery(new EventId(row.getObject("event_id", UUID.class)), Destination.valueOf(row.getString("destination")),
                DeliveryStatus.valueOf(row.getString("status")), row.getInt("attempts"), SqlTime.get(row, "next_attempt_at"),
                row.getString("last_error"), SqlTime.get(row, "finished_at"), row.getString("handled_by"),
                row.getString("handled_reason"), EventType.valueOf(row.getString("type")), row.getString("aggregate_type"),
                row.getObject("aggregate_id", UUID.class), customer(row),
                new OperationId(row.getObject("operation_id", UUID.class)), SqlTime.get(row, "occurred_at"));
    }

    private static CustomerId customer(ResultSet row) throws SQLException {
        var customer = row.getObject("customer_id", UUID.class);
        return customer == null ? null : new CustomerId(customer);
    }
}
