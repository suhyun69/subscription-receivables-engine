package com.example.subscription.finance.operation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationWork;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.PostingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** {@link Operations}의 구현. 락 순서는 요청 번호, 마감 상태, 고객이다. */
@Component
public class OperationRunner implements Operations {

    private static final Logger log = LoggerFactory.getLogger(OperationRunner.class);

    private static final int MAX_TRIES = 3;

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final PostingCalendar calendar;
    private final BusinessTime time;
    private final JsonMapper json;
    private final JsonMapper canonicalJson;

    OperationRunner(JdbcClient jdbc, PlatformTransactionManager transactionManager, PostingCalendar calendar,
            BusinessTime time, JsonMapper json) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        // 락을 기다렸다가 읽는 값은 앞선 거래가 저장한 최신 값이어야 한다.
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.calendar = calendar;
        this.time = time;
        this.json = json;
        this.canonicalJson = json.rebuild().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    }

    @Override
    public <T> T execute(OperationCommand command, Class<T> resultType, OperationWork<T> work) {
        return execute(command, null, resultType, work);
    }

    /** @param approvalId 승인을 실행하는 거래면 그 승인. 거래와 변경 이력에 함께 남는다 */
    @TlaAction({"R03.OperatorSends", "R06.Begin", "R06.Commit"})
    public <T> T execute(OperationCommand command, ApprovalId approvalId, Class<T> resultType, OperationWork<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("거래 안에서 다른 거래를 시작할 수 없다. OperationContext를 받는 메서드를 부른다");
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return transaction.execute(status -> runOnce(command, approvalId, resultType, work));
            } catch (PessimisticLockingFailureException e) {
                if (attempt == MAX_TRIES) {
                    throw e;
                }
                log.warn("락을 얻지 못해 다시 시도한다: {} {}번째", command.type(), attempt);
            }
        }
    }

    private <T> T runOnce(OperationCommand command, ApprovalId approvalId, Class<T> resultType, OperationWork<T> work) {
        Instant startedAt = time.now();
        LocalDate today = BusinessTime.dateOf(startedAt);
        LocalDate occurredOn = command.occurredOn() == null ? today : command.occurredOn();
        if (occurredOn.isAfter(today)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "일어나지 않은 거래는 기록할 수 없다: " + occurredOn);
        }
        // 번호는 보낸 사람마다 따로 센다. 다른 사람의 결과를 번호만으로 볼 수 없다.
        String scope = command.actor().id();
        String hash = payloadHash(command);
        var id = OperationId.newId();

        // 같은 번호를 처리 중인 거래가 있으면 여기서 끝날 때까지 기다린다.
        int claimed = jdbc.sql("""
                INSERT INTO idempotency_records (scope, key, payload_hash, operation_id, created_at)
                VALUES (?, ?, ?, ?, ?) ON CONFLICT (scope, key) DO NOTHING""")
                .params(scope, command.requestKey(), hash, id.value(), SqlTime.toSql(startedAt)).update();
        if (claimed == 0) {
            return json.readValue(previousResult(scope, command.requestKey(), hash), resultType);
        }

        LocalDate postingDate = calendar.lockPostingDate(occurredOn);
        if (command.customerId() != null) {
            lock(command.customerId());
        }
        // 기다리기 전에 정하면, 이미 답한 과거 시점의 기록이 뒤늦게 저장된다(R08-03).
        Instant recordedAt = time.now();
        UUID customer = command.customerId() == null ? null : command.customerId().value();
        UUID approval = approvalId == null ? null : approvalId.value();
        jdbc.sql("""
                INSERT INTO financial_operations (id, operation_key, type, customer_id, actor_id, reason, approval_id,
                                                  occurred_on, posting_date, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(id.value(), scope.length() + ":" + scope + ":" + command.requestKey(), command.type().name(),
                        customer, command.actor().id(), command.reason(), approval, occurredOn, postingDate,
                        SqlTime.toSql(recordedAt))
                .update();

        var context = new RunningOperation(id, command, approvalId, recordedAt, today, occurredOn, postingDate, jdbc,
                json);
        String result;
        try {
            T value = work.run(context);
            context.runBeforeSave();
            result = json.writeValueAsString(value);
        } finally {
            context.close();
        }
        if (!context.audited()) {
            throw new IllegalStateException("변경 이력이 없는 거래는 저장하지 않는다: " + command.type());
        }
        jdbc.sql("UPDATE idempotency_records SET result = ?::jsonb WHERE scope = ? AND key = ?")
                .params(result, scope, command.requestKey()).update();
        // 저장한 JSON을 다시 읽어 돌려준다. 나중에 다시 요청한 쪽과 같은 값을 받고, 읽을 수 없는 결과는 저장되지 않는다.
        return json.readValue(result, resultType);
    }

    @Override
    public void awaitInProgress(CustomerId customerId) {
        if (!awaitLock(customerId)) {
            // 행이 없어도 첫 거래가 넣고 아직 저장하지 않았을 수 있다. 같은 행을 넣어 보면 그 거래가 끝날 때까지 기다린다.
            insertLock(customerId);
            awaitLock(customerId);
        }
    }

    private boolean awaitLock(CustomerId customerId) {
        return jdbc.sql("SELECT customer_id FROM customer_locks WHERE customer_id = ? FOR SHARE")
                .param(customerId.value()).query(UUID.class).optional().isPresent();
    }

    /** 모든 거래는 저장 시각을 정하기 전에 마감 상태를 공유로 잠근다. 배타로 잠갔다가 바로 놓으면 앞선 거래가 모두 끝나 있다. */
    @Override
    public void awaitAllInProgress() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("트랜잭션 안에서 기다리면 끝날 때까지 모든 거래가 멈춘다");
        }
        jdbc.sql("SELECT id FROM posting_gate WHERE id = 1 FOR UPDATE").query(Integer.class).single();
    }

    private String previousResult(String scope, String key, String hash) {
        record Previous(String payloadHash, String result) {
        }
        var previous = jdbc.sql("SELECT payload_hash, result::text AS result FROM idempotency_records WHERE scope = ? AND key = ?")
                .params(scope, key).query(Previous.class).single();
        if (!previous.payloadHash().equals(hash)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT, "같은 요청 번호로 다른 내용을 보냈다");
        }
        return previous.result();
    }

    private void lock(CustomerId customer) {
        insertLock(customer);
        jdbc.sql("SELECT customer_id FROM customer_locks WHERE customer_id = ? FOR UPDATE")
                .param(customer.value()).query(UUID.class).single();
    }

    private void insertLock(CustomerId customer) {
        jdbc.sql("INSERT INTO customer_locks (customer_id) VALUES (?) ON CONFLICT DO NOTHING").param(customer.value()).update();
    }

    private String payloadHash(OperationCommand command) {
        var content = new LinkedHashMap<String, Object>();
        content.put("type", command.type());
        content.put("customerId", command.customerId());
        content.put("occurredOn", command.occurredOn());
        content.put("reason", command.reason());
        content.put("payload", command.payload());
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(
                    canonicalJson.writeValueAsString(content).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
