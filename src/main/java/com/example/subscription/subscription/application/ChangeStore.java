package com.example.subscription.subscription.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** 예약 변경의 저장과 조회. */
@Repository
class ChangeStore {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    ChangeStore(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    ScheduledChange get(ChangeId id) {
        return jdbc.sql("SELECT * FROM scheduled_changes WHERE id = ?").param(id.value()).query(this::map).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "예약 변경을 찾을 수 없다"));
    }

    List<ScheduledChange> findBySubscription(SubscriptionId id) {
        return jdbc.sql("SELECT * FROM scheduled_changes WHERE subscription_id = ? ORDER BY created_at, id")
                .param(id.value()).query(this::map).list();
    }

    /** 담당자를 기다리는 변경. 오래된 것부터다. */
    List<ScheduledChange> findHeld(int limit) {
        return jdbc.sql("SELECT * FROM scheduled_changes WHERE status = 'HELD' ORDER BY effective_date, created_at, id LIMIT ?")
                .param(limit).query(this::map).list();
    }

    /** 예약되어 있거나 보류된 변경. 예약한 순서다. */
    List<ScheduledChange> findOpen(SubscriptionId id) {
        return findBySubscription(id).stream()
                .filter(change -> change.status() == ChangeStatus.SCHEDULED || change.status() == ChangeStatus.HELD).toList();
    }

    /**
     * 다음에 적용할 변경(Q16). 보류된 변경이 있으면 해지만 적용한다.
     *
     * <p>이용 중이면 다음 회차가 시작하는 날까지의 변경만 돌려준다. 밀린 회차가 있을 때 그 뒤의 변경을 먼저
     * 적용하면 이미 지난 회차가 새 조건으로 청구되거나 빠진다.
     */
    Optional<ScheduledChange> nextDue(Subscription subscription, LocalDate date) {
        LocalDate through = subscription.status() == SubscriptionStatus.ACTIVE
                && subscription.nextServiceStart().isBefore(date) ? subscription.nextServiceStart() : date;
        return jdbc.sql("""
                SELECT * FROM scheduled_changes c WHERE subscription_id = ? AND status = 'SCHEDULED' AND effective_date <= ?
                AND (type = 'CANCEL' OR NOT EXISTS (SELECT 1 FROM scheduled_changes h
                     WHERE h.subscription_id = c.subscription_id AND h.status = 'HELD' AND h.effective_date <= ?))
                ORDER BY effective_date, CASE type WHEN 'CANCEL' THEN 0 WHEN 'PAUSE' THEN 1 ELSE 2 END, created_at, id
                LIMIT 1""").params(subscription.id().value(), through, through).query(this::map).optional();
    }

    /** 이용 중이 아니라서 청구 작업이 찾지 않는 구독 가운데 해지할 날이 된 것. */
    List<SubscriptionId> findCancellationsWithoutBilling(LocalDate date, int limit) {
        return jdbc.sql("""
                SELECT s.id FROM scheduled_changes c JOIN subscriptions s ON s.id = c.subscription_id
                WHERE c.type = 'CANCEL' AND c.status = 'SCHEDULED' AND c.effective_date <= ? AND s.status IN ('PAUSED', 'SUSPENDED')
                ORDER BY c.effective_date, c.id LIMIT ?""")
                .params(date, limit).query(UUID.class).list().stream().map(SubscriptionId::new).toList();
    }

    void insert(OperationContext context, ScheduledChange change) {
        boolean applied = change.status() == ChangeStatus.APPLIED;
        jdbc.sql("""
                INSERT INTO scheduled_changes (id, subscription_id, type, timing, target, effective_date, status, preview,
                    preview_digest, reason, requested_by, consent_ref, applied_operation_id, applied_at, created_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?)""")
                .params(change.id().value(), change.subscriptionId().value(), change.request().type().name(),
                        change.request().timing().name(), json.writeValueAsString(change.request()), change.effectiveDate(),
                        change.status().name(), json.writeValueAsString(change.preview()), change.previewDigest(),
                        change.reason(), change.requestedBy(), change.consentRef(),
                        applied ? context.id().value() : null, applied ? SqlTime.toSql(context.recordedAt()) : null,
                        SqlTime.toSql(context.recordedAt()))
                .update();
    }

    void markApplied(OperationContext context, ChangeId id) {
        requireUpdated(jdbc.sql("""
                UPDATE scheduled_changes SET status = 'APPLIED', applied_operation_id = ?, applied_at = ?
                WHERE id = ? AND status = 'SCHEDULED'""")
                .params(context.id().value(), SqlTime.toSql(context.recordedAt()), id.value()).update());
    }

    void markHeld(ChangeId id, String reason) {
        requireUpdated(jdbc.sql("UPDATE scheduled_changes SET status = 'HELD', held_reason = ? WHERE id = ? AND status = 'SCHEDULED'")
                .params(reason, id.value()).update());
    }

    /** 새로 확인받은 결과로 다시 예약한다. 적용일은 그대로다. {@code consentRef}가 없으면 이전 증빙을 남긴다. */
    void markReconfirmed(ChangeId id, ConfirmablePreview confirmed, String consentRef) {
        requireUpdated(jdbc.sql("""
                UPDATE scheduled_changes SET status = 'SCHEDULED', held_reason = NULL, preview = ?::jsonb, preview_digest = ?,
                    consent_ref = coalesce(?, consent_ref) WHERE id = ? AND status = 'HELD'""")
                .params(json.writeValueAsString(confirmed.preview()), confirmed.digest(), consentRef, id.value()).update());
    }

    void markWithdrawn(ChangeId id) {
        requireUpdated(jdbc.sql("UPDATE scheduled_changes SET status = 'WITHDRAWN' WHERE id = ? AND status IN ('SCHEDULED', 'HELD')")
                .param(id.value()).update());
    }

    private static void requireUpdated(int updated) {
        if (updated != 1) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 적용했거나 취소한 예약 변경이다");
        }
    }

    private ScheduledChange map(ResultSet row, int number) throws SQLException {
        UUID operation = row.getObject("applied_operation_id", UUID.class);
        return new ScheduledChange(new ChangeId(row.getObject("id", UUID.class)),
                new SubscriptionId(row.getObject("subscription_id", UUID.class)),
                json.readValue(row.getString("target"), ChangeRequest.class), row.getObject("effective_date", LocalDate.class),
                ChangeStatus.valueOf(row.getString("status")), json.readValue(row.getString("preview"), ChangePreview.class),
                row.getString("preview_digest"), row.getString("reason"), row.getString("requested_by"),
                row.getString("consent_ref"), row.getString("held_reason"),
                operation == null ? null : new OperationId(operation), SqlTime.get(row, "applied_at"), SqlTime.get(row, "created_at"));
    }
}
