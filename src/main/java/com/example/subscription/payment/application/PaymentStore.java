package com.example.subscription.payment.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PaymentMethodId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.payment.domain.AttemptKind;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.payment.domain.PaymentMethod;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 회수, 결제 시도, 결제수단의 저장과 조회. 바꿀 때마다 변경 이력을 함께 남긴다. */
@Repository
class PaymentStore {

    /** 번호 순서로 나눠 읽을 때의 처음. */
    static final UUID FIRST = new UUID(0, 0);

    private final JdbcClient jdbc;

    PaymentStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // 회수

    Optional<CollectionCase> findCase(ReceivableId id) {
        return jdbc.sql("SELECT * FROM collection_cases WHERE receivable_id = ?").param(id.value())
                .query(PaymentStore::collectionCase).optional();
    }

    CollectionCase collectionCase(ReceivableId id) {
        return findCase(id).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "자동 회수가 없는 채권이다"));
    }

    void insert(OperationContext context, CollectionCase created) {
        context.requireCustomer(created.customerId());
        jdbc.sql("""
                INSERT INTO collection_cases (receivable_id, customer_id, dunning_policy_id, initial_collection_date,
                    next_attempt_on, attempts_sent, max_attempts, status, stop_reason, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(created.receivableId().value(), created.customerId().value(), created.dunningPolicyId().value(),
                        created.initialCollectionDate(), created.nextAttemptOn(), created.attemptsSent(), created.maxAttempts(),
                        created.status().name(), created.stopReason(), SqlTime.toSql(context.recordedAt())).update();
        audit(context, "COLLECTION_OPENED", null, created);
    }

    void save(OperationContext context, String action, CollectionCase before, CollectionCase after) {
        context.requireCustomer(after.customerId());
        if (after.equals(before)) {
            return;
        }
        jdbc.sql("""
                UPDATE collection_cases SET initial_collection_date = ?, next_attempt_on = ?, attempts_sent = ?, status = ?,
                    stop_reason = ?, method_wait_ended_on = ? WHERE receivable_id = ?""")
                .params(after.initialCollectionDate(), after.nextAttemptOn(), after.attemptsSent(), after.status().name(),
                        after.stopReason(), after.methodWaitEndedOn(), after.receivableId().value()).update();
        audit(context, action, before, after);
    }

    private static void audit(OperationContext context, String action, CollectionCase before, CollectionCase after) {
        context.audit(new AuditEntry(action, "CollectionCase", after.receivableId().value(), before, after, context.today()));
    }

    /** 결제일이 됐고 끝나지 않은 결제가 없는 회수. */
    List<ReceivableId> dueCases(LocalDate today, UUID after, int limit) {
        return jdbc.sql("""
                SELECT c.receivable_id FROM collection_cases c
                WHERE c.status IN ('SCHEDULED', 'WAITING_RETRY') AND c.next_attempt_on <= ? AND c.receivable_id > ?
                  AND NOT EXISTS (SELECT 1 FROM payment_attempts a WHERE a.receivable_id = c.receivable_id
                                  AND a.status IN ('PREPARED', 'DISPATCHING', 'UNKNOWN'))
                ORDER BY c.receivable_id LIMIT ?""").params(today, after, limit)
                .query(UUID.class).list().stream().map(ReceivableId::new).toList();
    }

    /** 결제일을 기다리지 않아서, 다 갚아도 보내기 전의 확인으로는 닫히지 않는 회수. */
    List<ReceivableId> idleCases(UUID after, int limit) {
        return jdbc.sql("""
                SELECT receivable_id FROM collection_cases WHERE status IN ('NEEDS_METHOD', 'EXHAUSTED') AND receivable_id > ?
                ORDER BY receivable_id LIMIT ?""").params(after, limit)
                .query(UUID.class).list().stream().map(ReceivableId::new).toList();
    }

    List<ReceivableId> casesNeedingMethod(UUID after, int limit) {
        return jdbc.sql("""
                SELECT receivable_id FROM collection_cases WHERE status = 'NEEDS_METHOD' AND receivable_id > ?
                ORDER BY receivable_id LIMIT ?""").params(after, limit)
                .query(UUID.class).list().stream().map(ReceivableId::new).toList();
    }

    List<CollectionCase> casesNeedingMethod(CustomerId customer) {
        return jdbc.sql("SELECT * FROM collection_cases WHERE customer_id = ? AND status = 'NEEDS_METHOD' ORDER BY receivable_id")
                .param(customer.value()).query(PaymentStore::collectionCase).list();
    }

    /**
     * @param status   {@code null}이면 모두
     * @param customer {@code null}이면 모두
     * @param after    이 회수의 다음부터. {@code null}이면 처음부터
     */
    List<CollectionCase> searchCases(CollectionStatus status, CustomerId customer, ReceivableId after, int limit) {
        return jdbc.sql("""
                SELECT * FROM collection_cases
                WHERE (:status::text IS NULL OR status = :status) AND (:customer::uuid IS NULL OR customer_id = :customer)
                  AND (:after::uuid IS NULL OR (created_at, receivable_id) >
                       (SELECT c.created_at, c.receivable_id FROM collection_cases c WHERE c.receivable_id = :after))
                ORDER BY created_at, receivable_id LIMIT :limit""")
                .param("status", status == null ? null : status.name())
                .param("customer", customer == null ? null : customer.value())
                .param("after", after == null ? null : after.value()).param("limit", limit)
                .query(PaymentStore::collectionCase).list();
    }

    List<CustomerId> customersWithCases(UUID after, int limit) {
        return jdbc.sql("SELECT DISTINCT customer_id FROM collection_cases WHERE customer_id > ? ORDER BY customer_id LIMIT ?")
                .params(after, limit).query(UUID.class).list().stream().map(CustomerId::new).toList();
    }

    // 결제 시도

    PaymentAttempt attempt(AttemptId id) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE id = ?").param(id.value()).query(PaymentStore::attempt).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "결제 시도를 찾을 수 없다"));
    }

    Optional<PaymentAttempt> findAttempt(String provider, String requestKey) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE provider = ? AND provider_request_key = ?")
                .params(provider, requestKey).query(PaymentStore::attempt).optional();
    }

    /** 만든 순서다. */
    List<PaymentAttempt> attemptsOf(ReceivableId id) {
        return jdbc.sql("SELECT * FROM payment_attempts WHERE receivable_id = ? ORDER BY attempt_no").param(id.value())
                .query(PaymentStore::attempt).list();
    }

    /** 준비했거나 결과를 모르는 시도. 채권마다 최대 하나다(R03-04). */
    Optional<PaymentAttempt> unresolvedAttempt(ReceivableId id) {
        return attemptsOf(id).stream()
                .filter(attempt -> attempt.status() == AttemptStatus.PREPARED || attempt.awaitingResult()).findFirst();
    }

    List<AttemptId> preparedAttempts(UUID after, int limit) {
        return jdbc.sql("SELECT id FROM payment_attempts WHERE status = 'PREPARED' AND id > ? ORDER BY id LIMIT ?")
                .params(after, limit).query(UUID.class).list().stream().map(AttemptId::new).toList();
    }

    /** @param sentBefore 보내는 중인 것은 이때보다 먼저 보낸 것만. 그 뒤의 것은 아직 응답을 기다리는 중일 수 있다 */
    List<AttemptId> attemptsToVerify(Instant sentBefore, UUID after, int limit) {
        return jdbc.sql("""
                SELECT id FROM payment_attempts
                WHERE (status = 'UNKNOWN' OR (status = 'DISPATCHING' AND dispatched_at <= ?)) AND id > ? ORDER BY id LIMIT ?""")
                .params(SqlTime.toSql(sentBefore), after, limit).query(UUID.class).list().stream().map(AttemptId::new).toList();
    }

    /** 새 시도의 순번. 복원으로 앞 번호가 빠져 있을 수 있어 개수가 아니라 마지막 번호로 정한다. */
    int nextAttemptNo(ReceivableId id) {
        return jdbc.sql("SELECT coalesce(max(attempt_no), 0) + 1 FROM payment_attempts WHERE receivable_id = ?")
                .param(id.value()).query(Integer.class).single();
    }

    void insert(OperationContext context, String action, PaymentAttempt created) {
        context.requireCustomer(created.customerId());
        jdbc.sql("""
                INSERT INTO payment_attempts (id, receivable_id, customer_id, attempt_no, kind, amount, provider,
                    payment_method_id, provider_request_key, status, provider_txn_id, receipt_id, prepared_at, dispatched_at,
                    resolved_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(created.id().value(), created.receivableId().value(), created.customerId().value(), created.attemptNo(),
                        created.kind().name(), created.amount().amount(), created.provider(),
                        created.paymentMethodId() == null ? null : created.paymentMethodId().value(), created.requestKey(),
                        created.status().name(), created.providerTxnId(),
                        created.receiptId() == null ? null : created.receiptId().value(), SqlTime.toSql(created.preparedAt()),
                        SqlTime.toSql(created.dispatchedAt()), SqlTime.toSql(created.resolvedAt())).update();
        audit(context, action, null, created);
    }

    void save(OperationContext context, String action, PaymentAttempt before, PaymentAttempt after) {
        context.requireCustomer(after.customerId());
        jdbc.sql("""
                UPDATE payment_attempts SET status = ?, failure_class = ?, provider_txn_id = ?, receipt_id = ?,
                    dispatched_at = ?, resolved_at = ? WHERE id = ?""")
                .params(after.status().name(), after.failureClass() == null ? null : after.failureClass().name(),
                        after.providerTxnId(), after.receiptId() == null ? null : after.receiptId().value(),
                        SqlTime.toSql(after.dispatchedAt()), SqlTime.toSql(after.resolvedAt()), after.id().value()).update();
        audit(context, action, before, after);
    }

    private static void audit(OperationContext context, String action, PaymentAttempt before, PaymentAttempt after) {
        context.audit(new AuditEntry(action, "PaymentAttempt", after.id().value(), before, after, context.occurredOn()));
    }

    // 결제수단

    Optional<PaymentMethod> activeMethod(CustomerId customer) {
        return jdbc.sql("SELECT * FROM payment_methods WHERE customer_id = ? AND status = 'ACTIVE'").param(customer.value())
                .query(PaymentStore::method).optional();
    }

    /** 결제사에 보낼 때만 읽는다. 이력, 이벤트, 응답에 넣지 않는다. */
    String tokenOf(PaymentMethodId id) {
        return jdbc.sql("SELECT token_ref FROM payment_methods WHERE id = ?").param(id.value()).query(String.class).single();
    }

    /** 지금 쓰는 수단을 바꾼다. 이전 수단은 지난 결제의 기록으로 남는다. */
    void replaceMethod(OperationContext context, PaymentMethod method, String token) {
        context.requireCustomer(method.customerId());
        PaymentMethod before = activeMethod(method.customerId()).orElse(null);
        jdbc.sql("UPDATE payment_methods SET status = 'REPLACED' WHERE customer_id = ? AND status = 'ACTIVE'")
                .param(method.customerId().value()).update();
        jdbc.sql("""
                INSERT INTO payment_methods (id, customer_id, provider, token_ref, masked_display, status, created_at)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?)""")
                .params(method.id().value(), method.customerId().value(), method.provider(), token, method.maskedDisplay(),
                        SqlTime.toSql(method.createdAt())).update();
        context.audit(new AuditEntry("PAYMENT_METHOD_CHANGED", "PaymentMethod", method.id().value(), before, method,
                context.today()));
    }

    private static CollectionCase collectionCase(ResultSet row, int n) throws SQLException {
        return new CollectionCase(new ReceivableId(row.getObject("receivable_id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)),
                new PolicyVersionId(row.getObject("dunning_policy_id", UUID.class)),
                row.getObject("initial_collection_date", LocalDate.class), row.getObject("next_attempt_on", LocalDate.class),
                row.getInt("attempts_sent"), row.getInt("max_attempts"), CollectionStatus.valueOf(row.getString("status")),
                row.getString("stop_reason"), row.getObject("method_wait_ended_on", LocalDate.class));
    }

    private static PaymentAttempt attempt(ResultSet row, int n) throws SQLException {
        String failure = row.getString("failure_class");
        UUID method = row.getObject("payment_method_id", UUID.class);
        UUID receipt = row.getObject("receipt_id", UUID.class);
        return new PaymentAttempt(new AttemptId(row.getObject("id", UUID.class)),
                new ReceivableId(row.getObject("receivable_id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)), row.getInt("attempt_no"),
                AttemptKind.valueOf(row.getString("kind")), Money.won(row.getLong("amount")), row.getString("provider"),
                method == null ? null : new PaymentMethodId(method), row.getString("provider_request_key"),
                AttemptStatus.valueOf(row.getString("status")), failure == null ? null : FailureClass.valueOf(failure),
                row.getString("provider_txn_id"), receipt == null ? null : new ReceiptId(receipt),
                SqlTime.get(row, "prepared_at"), SqlTime.get(row, "dispatched_at"), SqlTime.get(row, "resolved_at"));
    }

    private static PaymentMethod method(ResultSet row, int n) throws SQLException {
        return new PaymentMethod(new PaymentMethodId(row.getObject("id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)), row.getString("provider"),
                row.getString("masked_display"), SqlTime.get(row, "created_at"));
    }
}
