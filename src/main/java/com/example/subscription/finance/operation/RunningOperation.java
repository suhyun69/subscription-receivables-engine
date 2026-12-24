package com.example.subscription.finance.operation;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** 진행 중인 거래. 변경 이력과 이벤트를 같은 트랜잭션에서 바로 저장한다. */
final class RunningOperation implements OperationContext {

    private final OperationId id;
    private final OperationCommand command;
    private final ApprovalId approvalId;
    private final Instant recordedAt;
    private final LocalDate today;
    private final LocalDate occurredOn;
    private final LocalDate postingDate;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Map<Object, Runnable> beforeSave = new LinkedHashMap<>();

    private boolean audited;
    private boolean closed;

    RunningOperation(OperationId id, OperationCommand command, ApprovalId approvalId, Instant recordedAt, LocalDate today,
            LocalDate occurredOn, LocalDate postingDate, JdbcClient jdbc, JsonMapper json) {
        this.id = id;
        this.command = command;
        this.approvalId = approvalId;
        this.recordedAt = recordedAt;
        this.today = today;
        this.occurredOn = occurredOn;
        this.postingDate = postingDate;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public OperationId id() {
        return id;
    }

    @Override
    public Actor actor() {
        return command.actor();
    }

    @Override
    public Optional<CustomerId> customerId() {
        return Optional.ofNullable(command.customerId());
    }

    @Override
    public String reason() {
        return command.reason();
    }

    @Override
    public Instant recordedAt() {
        return recordedAt;
    }

    @Override
    public LocalDate today() {
        return today;
    }

    @Override
    public LocalDate occurredOn() {
        return occurredOn;
    }

    @Override
    public LocalDate postingDate() {
        return postingDate;
    }

    @Override
    public void requireCustomer(CustomerId owner) {
        requireOpen();
        if (owner == null || !owner.equals(command.customerId())) {
            throw new IllegalStateException("잠그지 않은 고객의 자료다: " + owner);
        }
    }

    @Override
    public void audit(AuditEntry entry) {
        requireOpen();
        jdbc.sql("""
                INSERT INTO audit_logs (id, operation_id, actor_id, action, entity_type, entity_id, before_value,
                                        after_value, effective_date, reason, approval_id, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?)""")
                .params(UUID.randomUUID(), id.value(), command.actor().id(), entry.action(), entry.entityType(),
                        entry.entityId(), toJson(entry.before()), toJson(entry.after()), entry.effectiveDate(),
                        command.reason(), approvalId == null ? null : approvalId.value(), SqlTime.toSql(recordedAt))
                .update();
        audited = true;
    }

    @Override
    public void publish(DomainEvent event) {
        requireOpen();
        var eventId = EventId.newId();
        UUID customer = command.customerId() == null ? null : command.customerId().value();
        jdbc.sql("""
                INSERT INTO outbox_events (event_id, type, schema_version, aggregate_type, aggregate_id, customer_id,
                                           payload, operation_id, occurred_at)
                VALUES (?, ?, 1, ?, ?, ?, ?::jsonb, ?, ?)""")
                .params(eventId.value(), event.type().name(), event.type().aggregateType(), event.aggregateId(), customer,
                        json.writeValueAsString(event.payload()), id.value(), SqlTime.toSql(recordedAt))
                .update();
        deliverTo("EXTERNAL_SYSTEM", eventId);
        if (event.type().notifiesCustomer() && customer != null) {
            deliverTo("CUSTOMER_NOTIFICATION", eventId);
        }
    }

    private void deliverTo(String destination, EventId eventId) {
        jdbc.sql("INSERT INTO deliveries (event_id, destination, next_attempt_at) VALUES (?, ?, ?)")
                .params(eventId.value(), destination, SqlTime.toSql(recordedAt)).update();
    }

    @Override
    public void beforeSave(Object key, Runnable action) {
        requireOpen();
        beforeSave.putIfAbsent(key, action);
    }

    void runBeforeSave() {
        beforeSave.values().forEach(Runnable::run);
    }

    boolean audited() {
        return audited;
    }

    /** 거래가 끝난 뒤에 쓰면 트랜잭션 밖에서 저장되므로 막는다. */
    void close() {
        closed = true;
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("이미 끝난 거래다: " + id);
        }
    }

    private String toJson(Object value) {
        return value == null ? null : json.writeValueAsString(value);
    }
}
