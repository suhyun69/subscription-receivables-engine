package com.example.subscription.testing;

import java.time.LocalDate;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 다른 모듈의 자료를 SQL로 바로 만든다. 맡은 모듈의 테스트가 앞 단계의 자료를 필요로 할 때만 쓴다.
 * 외래 키를 채우기 위한 것이라 변경 이력이나 원장 기록은 없다.
 */
@AutoConfiguration
public class TestData {

    private final JdbcClient jdbc;

    public TestData(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public OperationId operation() {
        var id = OperationId.newId();
        run("""
                INSERT INTO financial_operations (id, operation_key, type, actor_id, occurred_on, posting_date, recorded_at)
                VALUES (?, ?, 'TEST', 'test', '2026-03-02', '2026-03-02', now())""", id.value(), "test:" + id);
        return id;
    }

    public PlanVersionId planVersion(Money price) {
        UUID plan = UUID.randomUUID();
        var id = PlanVersionId.newId();
        run("INSERT INTO plans VALUES (?, ?, '기본', '조건', 'ON_SALE', now())", plan, plan.toString());
        run("""
                INSERT INTO plan_versions VALUES
                (?, ?, 1, ?, 'MONTHLY', 'NEW_SUBSCRIBERS', '2020-01-01', 'PUBLISHED', now(), 'test', now())""",
                id.value(), plan, price.amount());
        return id;
    }

    /** @param family {@code BILLING}, {@code DISCOUNT}, {@code DUNNING} */
    public PolicyVersionId policy(String family, String configJson) {
        var id = PolicyVersionId.newId();
        run("""
                INSERT INTO policy_versions VALUES
                (?, ?, ?, 1, ?::jsonb, '2020-01-01', 'PUBLISHED', now(), 'test', now())""",
                id.value(), family, id.toString(), configJson);
        return id;
    }

    /** 이용 중인 구독과 계약 조건. 월 10,000원, 기한 7일, 재시도 1·3·7일이고 다음 회차는 1번이다. */
    public SubscriptionId subscription(CustomerId customer, LocalDate joinedOn) {
        var id = SubscriptionId.newId();
        run("INSERT INTO subscriptions VALUES (?, ?, 'ACTIVE', NULL, ?, ?, 1, ?, now(), 0)",
                id.value(), customer.value(), joinedOn, joinedOn.getDayOfMonth(), joinedOn);
        run("INSERT INTO subscription_terms VALUES (?, ?, 1, ?, ?, NULL, ?, ?, NULL, ?, now())",
                UUID.randomUUID(), id.value(), planVersion(Money.won(10_000)).value(),
                policy("BILLING", "{\"dueAfterDays\": 7}").value(),
                policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}").value(), joinedOn, operation().value());
        return id;
    }

    /** 확정된 회차. 청구 문서는 만들지 않는다. */
    public CycleId finalizedCycle(SubscriptionId subscription, int number, LocalDate start, LocalDate end) {
        var id = CycleId.newId();
        run("""
                INSERT INTO billing_cycles
                SELECT ?, s.id, ?, 'REGULAR', d.s, d.e, d.s, d.e, d.s, d.s + 7, d.s, 'FINALIZED',
                       (SELECT t.id FROM subscription_terms t WHERE t.subscription_id = s.id ORDER BY seq DESC LIMIT 1),
                       NULL, d.s, now(), 0
                FROM subscriptions s, (SELECT ?::date AS s, ?::date AS e) d WHERE s.id = ?""",
                id.value(), number, start, end, subscription.value());
        return id;
    }

    /** 잔액이 {@code amount}인 채권. 원장 기록은 없다. */
    public ReceivableId receivable(CycleId cycle, Money amount) {
        var id = ReceivableId.newId();
        run("""
                INSERT INTO receivables (id, cycle_id, subscription_id, customer_id, due_date, zero_charge,
                                         principal, balance, opened_at)
                SELECT ?, c.id, s.id, s.customer_id, c.due_date, ? = 0, ?, ?, now()
                FROM billing_cycles c JOIN subscriptions s ON s.id = c.subscription_id WHERE c.id = ?""",
                id.value(), amount.amount(), amount.amount(), amount.amount(), cycle.value());
        return id;
    }

    /** 새 고객의 첫 회차 채권. */
    public ReceivableId receivable(CustomerId customer, Money amount) {
        LocalDate start = LocalDate.of(2026, 3, 2);
        return receivable(finalizedCycle(subscription(customer, start), 1, start, start.plusMonths(1)), amount);
    }

    /** @param customer 입금자를 모르면 {@code null} */
    public ReceiptId receipt(CustomerId customer, Money amount) {
        var id = ReceiptId.newId();
        UUID operation = operation().value();
        run("""
                INSERT INTO receipts (id, customer_id, method, source, source_account, external_txn_id, proof_ref,
                                      received_at, gross, last_seq, operation_id, recorded_at)
                VALUES (?, ?, 'BANK_TRANSFER', 'test-bank', 'test-account', ?, 'proof', now(), ?, 1, ?, now())""",
                id.value(), customer == null ? null : customer.value(), id.toString(), amount.amount(), operation);
        // 충당의 귀속일은 수납의 변동 기록으로 정한다.
        run("""
                INSERT INTO receipt_movements (id, receipt_id, seq, operation_id, kind, amount, available_after, occurred_on,
                                               posting_date, recorded_at)
                VALUES (?, ?, 1, ?, 'RECEIVE', ?, ?, '2026-03-02', '2026-03-02', now())""",
                UUID.randomUUID(), id.value(), operation, amount.amount(), amount.amount());
        return id;
    }

    private void run(String sql, Object... params) {
        jdbc.sql(sql).params(params).update();
    }
}
