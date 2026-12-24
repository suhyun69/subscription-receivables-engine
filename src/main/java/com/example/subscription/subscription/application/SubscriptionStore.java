package com.example.subscription.subscription.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 구독, 계약 조건, 이용 가능 여부의 저장과 조회. */
@Repository
class SubscriptionStore implements SubscriptionQueries {

    /** 이용정지의 원인. 미납으로 정지된 것만 미수를 모두 내면 저절로 풀린다(Q07). */
    enum SuspendedFor { ARREARS, OPERATOR }

    private final JdbcClient jdbc;

    SubscriptionStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Subscription get(SubscriptionId id) {
        return jdbc.sql("SELECT * FROM subscriptions WHERE id = ?").param(id.value())
                .query(SubscriptionStore::mapSubscription).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "구독을 찾을 수 없다"));
    }

    /** 바꾸기 전에 읽는다. 잠근 고객의 구독이 아니면 거부한다. */
    Subscription getLocked(OperationContext context, SubscriptionId id) {
        Subscription subscription = get(id);
        context.requireCustomer(subscription.customerId());
        return subscription;
    }

    @Override
    public SubscriptionTerm termOn(SubscriptionId id, LocalDate date) {
        return jdbc.sql("""
                SELECT * FROM subscription_terms WHERE subscription_id = ? AND effective_from <= ?
                ORDER BY seq DESC LIMIT 1""").params(id.value(), date).query(SubscriptionStore::mapTerm).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "그 날짜에 유효한 계약 조건이 없다"));
    }

    SubscriptionTerm latestTerm(SubscriptionId id) {
        return jdbc.sql("SELECT * FROM subscription_terms WHERE subscription_id = ? ORDER BY seq DESC LIMIT 1")
                .param(id.value()).query(SubscriptionStore::mapTerm).single();
    }

    @Override
    public List<Subscription> findByCustomer(CustomerId customerId) {
        return jdbc.sql("SELECT * FROM subscriptions WHERE customer_id = ? ORDER BY created_at, id")
                .param(customerId.value()).query(SubscriptionStore::mapSubscription).list();
    }

    /** 담당자를 기다리는 구독은 어차피 확정하지 못하므로 뺀다(Q32). 넣으면 쌓인 건이 목록의 앞을 차지한다. */
    @Override
    public List<Subscription> findDueForBilling(LocalDate date, int limit) {
        return jdbc.sql("""
                SELECT * FROM subscriptions s WHERE status = 'ACTIVE' AND next_service_start <= ?
                AND NOT EXISTS (SELECT 1 FROM scheduled_changes c WHERE c.subscription_id = s.id
                                AND c.status = 'HELD' AND c.effective_date <= s.next_service_start)
                ORDER BY next_service_start, id LIMIT ?""")
                .params(date, limit).query(SubscriptionStore::mapSubscription).list();
    }

    @Override
    public boolean hasUnappliedChange(SubscriptionId id, LocalDate date) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM scheduled_changes
                               WHERE subscription_id = ? AND status IN ('SCHEDULED', 'HELD') AND effective_date <= ?)""")
                .params(id.value(), date).query(Boolean.class).single();
    }

    SuspendedFor suspendedFor(SubscriptionId id) {
        return jdbc.sql("SELECT suspended_for FROM subscriptions WHERE id = ? AND suspended_for IS NOT NULL")
                .param(id.value()).query(SuspendedFor.class).optional().orElse(null);
    }

    boolean entitled(SubscriptionId id) {
        return jdbc.sql("""
                SELECT e.allowed FROM entitlement_history e
                WHERE e.subscription_id = ? ORDER BY e.recorded_at DESC, e.effective_from DESC LIMIT 1""")
                .param(id.value()).query(Boolean.class).optional().orElse(false);
    }

    void insert(OperationContext context, Subscription subscription) {
        jdbc.sql("INSERT INTO subscriptions VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?)")
                .params(subscription.id().value(), subscription.customerId().value(), subscription.status().name(),
                        subscription.joinedOn(), subscription.anchorDay(), subscription.nextCycleNumber(),
                        subscription.nextServiceStart(), SqlTime.toSql(context.recordedAt()), subscription.version())
                .update();
    }

    /** 상태, 기준일, 다음 회차의 시작일을 바꾼다. 고객 락 안에서 읽은 버전이어야 한다. */
    void update(Subscription before, SubscriptionStatus status, SuspendedFor suspendedFor, int anchorDay,
            LocalDate nextServiceStart) {
        int updated = jdbc.sql("""
                UPDATE subscriptions SET status = ?, suspended_for = ?, anchor_day = ?, next_service_start = ?, version = version + 1
                WHERE id = ? AND version = ?""")
                .params(status.name(), suspendedFor == null ? null : suspendedFor.name(), anchorDay, nextServiceStart,
                        before.id().value(), before.version())
                .update();
        requireUpdated(updated);
    }

    void advance(SubscriptionId id, int finalizedCycleNumber, LocalDate nextServiceStart) {
        int updated = jdbc.sql("""
                UPDATE subscriptions SET next_cycle_number = next_cycle_number + 1, next_service_start = ?, version = version + 1
                WHERE id = ? AND status = 'ACTIVE' AND next_cycle_number = ? AND next_service_start < ?""")
                .params(nextServiceStart, id.value(), finalizedCycleNumber, nextServiceStart).update();
        requireUpdated(updated);
    }

    /** @param changeId 처음 계약이면 {@code null} */
    void addTerm(OperationContext context, SubscriptionId id, SubscriptionTerm term, ChangeId changeId) {
        jdbc.sql("""
                INSERT INTO subscription_terms
                SELECT ?, ?, coalesce(max(seq), 0) + 1, ?, ?, ?, ?, ?, ?, ?, ? FROM subscription_terms WHERE subscription_id = ?""")
                .params(term.id(), id.value(), term.planVersionId().value(), term.billingPolicyId().value(),
                        term.discountPolicyId() == null ? null : term.discountPolicyId().value(),
                        term.dunningPolicyId().value(), term.effectiveFrom(), changeId == null ? null : changeId.value(),
                        context.id().value(), SqlTime.toSql(context.recordedAt()), id.value())
                .update();
    }

    void addEntitlement(OperationContext context, SubscriptionId id, boolean allowed, LocalDate from, String reason) {
        jdbc.sql("INSERT INTO entitlement_history VALUES (?, ?, ?, ?, ?, ?, ?)")
                .params(UUID.randomUUID(), id.value(), allowed, from, reason, context.id().value(),
                        SqlTime.toSql(context.recordedAt()))
                .update();
    }

    private static void requireUpdated(int updated) {
        if (updated != 1) {
            throw new BusinessException(ErrorCode.VERSION_CONFLICT, "구독이 그 사이에 바뀌었다");
        }
    }

    private static Subscription mapSubscription(ResultSet row, int number) throws SQLException {
        return new Subscription(new SubscriptionId(row.getObject("id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)), SubscriptionStatus.valueOf(row.getString("status")),
                row.getObject("joined_on", LocalDate.class), row.getInt("anchor_day"), row.getInt("next_cycle_number"),
                row.getObject("next_service_start", LocalDate.class), row.getLong("version"));
    }

    private static SubscriptionTerm mapTerm(ResultSet row, int number) throws SQLException {
        UUID discount = row.getObject("discount_policy_id", UUID.class);
        return new SubscriptionTerm(row.getObject("id", UUID.class),
                new PlanVersionId(row.getObject("plan_version_id", UUID.class)),
                new PolicyVersionId(row.getObject("billing_policy_id", UUID.class)),
                discount == null ? null : new PolicyVersionId(discount),
                new PolicyVersionId(row.getObject("dunning_policy_id", UUID.class)),
                row.getObject("effective_from", LocalDate.class));
    }
}
