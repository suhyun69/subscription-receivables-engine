package com.example.subscription.finance.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.OperationWork;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class OperationRunnerTest {

    private static final Actor KIM = new Actor("kim", Set.of(Role.FINANCE_OPERATOR), null);
    private static final Actor LEE = new Actor("lee", Set.of(Role.FINANCE_OPERATOR), null);

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    Operations operations;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MutableClock clock;

    record Result(int number) {
    }

    @Test
    @TlaInvariant("R03.R03_08_RequestOnce")
    void R03_08_같은_요청_번호를_동시에_보내도_한_번만_처리하고_같은_결과를_준다() throws Exception {
        var runs = new AtomicInteger();
        var results = concurrently(8, i -> operations.execute(command(KIM, "key", "내용"), Result.class, context -> {
            pause(100);
            audit(context);
            return new Result(runs.incrementAndGet());
        }));

        assertThat(runs).hasValue(1);
        assertThat(results).containsOnly(new Result(1));
        assertThat(count("financial_operations")).isEqualTo(1);
        assertThat(count("audit_logs")).isEqualTo(1);
    }

    @Test
    @TlaInvariant("R03.R03_08_RequestOnce")
    void R03_08_같은_번호에_내용이_다르면_거부한다() {
        run(command(KIM, "key", "내용"), this::audit);
        assertThatThrownBy(() -> run(command(KIM, "key", "다른 내용"), this::audit)).satisfies(is(ErrorCode.IDEMPOTENCY_CONFLICT));
        assertThatThrownBy(() -> run(new OperationCommand(OperationType.ALLOCATE, "key", "내용", KIM, CustomerId.newId(), null, "사유"),
                this::audit)).satisfies(is(ErrorCode.IDEMPOTENCY_CONFLICT));
        assertThat(count("financial_operations")).isEqualTo(1);
    }

    @Test
    void 요청_번호는_보낸_사람마다_따로_센다() {
        run(command(KIM, "key", "내용"), this::audit);
        run(command(LEE, "key", "다른 내용"), this::audit);
        assertThat(count("financial_operations")).isEqualTo(2);
    }

    @Test
    @TlaInvariant({"R06.R06_03_SavedWithAudit", "R06.R06_04_OnlySavedDelivered"})
    void R06_03_처리하다_실패하면_거래와_이력과_전달할_것이_모두_없고_같은_번호를_다시_쓸_수_있다() {
        assertThatThrownBy(() -> run(command(KIM, "key", "내용"), context -> {
            audit(context);
            publish(context, EventType.RECEIPT_RECORDED);
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "잔액이 모자란다");
        })).satisfies(is(ErrorCode.BALANCE_CHANGED));
        for (String table : List.of("financial_operations", "audit_logs", "outbox_events", "deliveries", "idempotency_records")) {
            assertThat(count(table)).as(table).isZero();
        }

        run(command(KIM, "key", "내용"), this::audit);
        assertThat(count("financial_operations")).isEqualTo(1);
    }

    @Test
    @TlaInvariant("R06.R06_03_SavedWithAudit")
    void R06_03_저장하기_직전에_연결이_끊기면_아무것도_남지_않는다() {
        assertThatThrownBy(() -> run(command(KIM, "key", "내용"), context -> {
            audit(context);
            publish(context, EventType.RECEIPT_RECORDED);
            killConnection();
        })).isInstanceOf(RuntimeException.class);
        assertThat(count("financial_operations")).isZero();
        assertThat(count("audit_logs")).isZero();
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    @TlaInvariant("R06.R06_03_SavedWithAudit")
    void R06_03_변경_이력을_남기지_않은_거래는_저장하지_않는다() {
        assertThatThrownBy(() -> run(command(KIM, "key", "내용"), context -> publish(context, EventType.RECEIPT_RECORDED)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count("financial_operations")).isZero();
        assertThat(count("outbox_events")).isZero();
    }

    @Test
    void 고객_안내가_필요한_결과는_안내와_외부_전달을_함께_요청한다() {
        run(command(KIM, "a", "내용"), context -> {
            audit(context);
            publish(context, EventType.PAYMENT_FAILED);
        });
        run(command(KIM, "b", "내용"), context -> {
            audit(context);
            publish(context, EventType.RECEIPT_RECORDED);
        });
        assertThat(jdbc.sql("""
                SELECT e.type || ':' || d.destination FROM outbox_events e JOIN deliveries d USING (event_id) ORDER BY 1""")
                .query(String.class).list())
                .containsExactly("PAYMENT_FAILED:CUSTOMER_NOTIFICATION", "PAYMENT_FAILED:EXTERNAL_SYSTEM",
                        "RECEIPT_RECORDED:EXTERNAL_SYSTEM");
    }

    @Test
    void 같은_고객의_거래는_한_줄로_세우고_나중_거래가_앞선_결과를_읽는다() throws Exception {
        concurrently(8, i -> run(command(KIM, "key-" + i, "내용"), context -> {
            long before = count("audit_logs");
            pause(20);
            // 앞선 거래의 이력이 모두 보여야 한다. 하나라도 겹쳐 돌면 같은 수를 읽는다.
            context.audit(new AuditEntry("N" + before, "Test", UUID.randomUUID(), null, before, context.today()));
        }));
        assertThat(jdbc.sql("SELECT count(DISTINCT action) FROM audit_logs").query(Long.class).single()).isEqualTo(8);
    }

    @Test
    void 다른_고객의_거래는_서로_기다리지_않는다() throws Exception {
        var bothInside = new CountDownLatch(2);
        concurrently(2, i -> run(new OperationCommand(OperationType.ALLOCATE, "key-" + i, "내용", KIM, CustomerId.newId(), null, null),
                context -> {
                    audit(context);
                    bothInside.countDown();
                    await(bothInside);
                }));
        assertThat(count("financial_operations")).isEqualTo(2);
    }

    @Test
    void 락을_얻지_못하면_정한_횟수만_처음부터_다시_한다() {
        var runs = new AtomicInteger();
        run(command(KIM, "key", "내용"), context -> {
            audit(context);
            if (runs.incrementAndGet() < 3) {
                throw new CannotAcquireLockException("교착");
            }
        });
        assertThat(runs).hasValue(3);
        assertThat(count("audit_logs")).isEqualTo(1);

        runs.set(0);
        assertThatThrownBy(() -> run(command(KIM, "other", "내용"), context -> {
            runs.incrementAndGet();
            throw new CannotAcquireLockException("교착");
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(runs).hasValue(3);
    }

    @Test
    void 실제_교착이_생겨도_두_거래가_모두_끝난다() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        jdbc.sql("INSERT INTO customer_locks (customer_id) VALUES (?), (?)").params(a, b).update();
        var crossed = new CountDownLatch(2);
        concurrently(2, i -> run(new OperationCommand(OperationType.ALLOCATE, "key-" + i, "내용", KIM, CustomerId.newId(), null, null),
                context -> {
                    lockRow(i == 0 ? a : b);
                    crossed.countDown();
                    await(crossed);
                    lockRow(i == 0 ? b : a);
                    audit(context);
                }));
        assertThat(count("financial_operations")).isEqualTo(2);
    }

    @Test
    @TlaInvariant("R08.R08_03_PastAnswerStable")
    void R08_03_여러_고객을_조회하기_전에_진행_중인_거래를_모두_기다린다() throws Exception {
        var started = new CountDownLatch(2);
        var finish = new CountDownLatch(1);
        var running = IntStream.range(0, 2).mapToObj(i -> CompletableFuture.runAsync(() -> run(
                new OperationCommand(OperationType.ALLOCATE, "key-" + i, "내용", KIM, CustomerId.newId(), null, null),
                context -> {
                    audit(context);
                    started.countDown();
                    await(finish);
                }))).toList();
        await(started);
        var saved = CompletableFuture.supplyAsync(() -> {
            operations.awaitAllInProgress();
            return count("financial_operations");
        });
        awaitLockWait();
        assertThat(saved).isNotDone();
        finish.countDown();
        assertThat(saved.get(10, TimeUnit.SECONDS)).isEqualTo(2);
        for (var operation : running) {
            operation.get(10, TimeUnit.SECONDS);
        }
        // 잠금을 놓았으므로 다음 거래가 막히지 않는다.
        run(command(KIM, "next", "내용"), this::audit);
    }

    /** 고객의 첫 거래는 고객 락의 행도 함께 저장하므로, 그 행이 아직 보이지 않아도 기다려야 한다. */
    @Test
    @TlaInvariant("R08.R08_03_PastAnswerStable")
    void R08_03_고객의_첫_거래가_진행_중이어도_끝날_때까지_기다린다() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var running = CompletableFuture.runAsync(() -> run(command(KIM, "first", "내용"), context -> {
            audit(context);
            started.countDown();
            await(finish);
        }));
        await(started);
        var saved = CompletableFuture.supplyAsync(() -> {
            operations.awaitInProgress(customer);
            return count("financial_operations");
        });
        awaitLockWait();
        assertThat(saved).isNotDone();
        finish.countDown();
        assertThat(saved.get(10, TimeUnit.SECONDS)).isEqualTo(1);
        running.get(10, TimeUnit.SECONDS);
        run(command(KIM, "next", "내용"), this::audit);
    }

    @Test
    void 거래_안에서는_모든_거래를_기다릴_수_없다() {
        assertThatThrownBy(() -> run(command(KIM, "key", "내용"), context -> operations.awaitAllInProgress()))
                .isInstanceOf(IllegalStateException.class);
    }

    /** 기다리기 전에 정한 시각으로 저장하면, 이미 답한 어제의 잔액이 바뀐다. */
    @Test
    @TlaInvariant("R08.R08_03_PastAnswerStable")
    void R08_03_자정을_넘겨_락을_기다린_거래의_저장_시각은_락을_잡은_뒤다() throws Exception {
        jdbc.sql("INSERT INTO customer_locks (customer_id) VALUES (?)").param(customer.value()).update();
        var saved = new AtomicReference<OperationContext>();
        try (var other = TestPostgres.connectAsApp(); var statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM customer_locks WHERE customer_id = '" + customer.value() + "' FOR UPDATE");
            var waiting = CompletableFuture.runAsync(() -> run(command(KIM, "key", "내용"), context -> {
                audit(context);
                saved.set(context);
            }));
            awaitLockWait();
            clock.moveTo(LocalDate.of(2026, 3, 3));
            other.rollback();
            waiting.get(10, TimeUnit.SECONDS);
        }
        assertThat(saved.get().recordedAt()).isEqualTo(clock.instant());
        // 요청한 날의 거래인 것은 바뀌지 않는다.
        assertThat(saved.get().today()).isEqualTo(LocalDate.of(2026, 3, 2));
        assertThat(saved.get().postingDate()).isEqualTo(LocalDate.of(2026, 3, 2));
    }

    @Test
    void 저장하기_직전의_처리는_업무가_끝난_뒤_대상마다_한_번_하고_실패하면_모두_되돌린다() {
        var order = new java.util.ArrayList<String>();
        run(command(KIM, "key", "내용"), context -> {
            context.beforeSave("a", () -> order.add("a"));
            context.beforeSave("b", () -> order.add("b"));
            context.beforeSave("a", () -> order.add("두 번째 a"));
            order.add("업무");
            // 이력은 저장하기 직전에 남겨도 된다.
            context.beforeSave("audit", () -> audit(context));
        });
        assertThat(order).containsExactly("업무", "a", "b");
        assertThatThrownBy(() -> run(command(KIM, "other", "내용"), context -> {
            audit(context);
            context.beforeSave("a", () -> {
                throw new BusinessException(ErrorCode.INVALID_STATE, "안 된다");
            });
        })).satisfies(is(ErrorCode.INVALID_STATE));
        assertThat(count("financial_operations")).isEqualTo(1);
    }

    @Test
    void 거래_안에서_다른_거래를_시작할_수_없다() {
        assertThatThrownBy(() -> run(command(KIM, "key", "내용"), context -> run(command(KIM, "inner", "내용"), this::audit)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(count("financial_operations")).isZero();
    }

    @Test
    void 끝난_거래와_잠그지_않은_고객의_자료는_쓸_수_없다() {
        var leaked = new AtomicReference<OperationContext>();
        run(command(KIM, "key", "내용"), context -> {
            context.requireCustomer(customer);
            assertThatThrownBy(() -> context.requireCustomer(CustomerId.newId())).isInstanceOf(IllegalStateException.class);
            audit(context);
            leaked.set(context);
        });
        assertThatThrownBy(() -> audit(leaked.get())).isInstanceOf(IllegalStateException.class);
        assertThat(count("audit_logs")).isEqualTo(1);
    }

    @Test
    void 일어난_날과_귀속일을_따로_남기고_미래의_거래는_거부한다() {
        var occurredOn = LocalDate.of(2026, 2, 27);
        operations.execute(new OperationCommand(OperationType.RECORD_RECEIPT, "key", "내용", KIM, null, occurredOn, null),
                Void.class, context -> {
                    assertThat(context.occurredOn()).isEqualTo(occurredOn);
                    assertThat(context.postingDate()).isEqualTo(occurredOn);
                    assertThat(context.today()).isEqualTo(LocalDate.of(2026, 3, 2));
                    assertThat(context.customerId()).isEmpty();
                    audit(context);
                    return null;
                });
        assertThatThrownBy(() -> operations.execute(new OperationCommand(OperationType.RECORD_RECEIPT, "key-2", "내용", KIM, null,
                LocalDate.of(2026, 3, 3), null), Void.class, context -> null)).satisfies(is(ErrorCode.INVALID_REQUEST));
    }

    private OperationCommand command(Actor actor, String key, Object payload) {
        return new OperationCommand(OperationType.ALLOCATE, key, payload, actor, customer, null, "사유");
    }

    private interface Body {
        void run(OperationContext context);
    }

    @Test
    void 이벤트의_금액은_정한_이름으로만_넣는다() {
        assertThatThrownBy(() -> new DomainEvent(EventType.RECEIPT_RECORDED, UUID.randomUUID(), Map.of("amount", 1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private Void run(OperationCommand command, Body body) {
        return operations.execute(command, Void.class, (OperationWork<Void>) context -> {
            body.run(context);
            return null;
        });
    }

    private void audit(OperationContext context) {
        context.audit(new AuditEntry("TESTED", "Test", UUID.randomUUID(), null, Map.of("값", 1), context.today()));
    }

    private void publish(OperationContext context, EventType type) {
        context.publish(new DomainEvent(type, UUID.randomUUID(), Map.of("amountMinor", 1)));
    }

    private void lockRow(UUID id) {
        jdbc.sql("SELECT customer_id FROM customer_locks WHERE customer_id = ? FOR UPDATE").param(id).query(UUID.class).single();
    }

    /** 이 트랜잭션이 쓰는 DB 연결을 서버에서 끊는다. */
    private void killConnection() {
        int pid = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            statement.execute("SELECT pg_terminate_backend(" + pid + ")");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private interface Indexed<T> {
        T run(int index);
    }

    /** 실제 스레드에서 동시에 시작한다. 하나라도 실패하면 테스트가 실패한다. */
    private static <T> List<T> concurrently(int threads, Indexed<T> task) throws Exception {
        var start = new CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            var futures = IntStream.range(0, threads).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                await(start);
                return task.run(i);
            }, pool)).toList();
            start.countDown();
            var results = new java.util.ArrayList<T>();
            for (var future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(4, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitLockWait() {
        for (int i = 0; i < 300; i++) {
            if (jdbc.sql("SELECT count(*) FROM pg_locks WHERE NOT granted").query(Long.class).single() > 0) {
                return;
            }
            pause(10);
        }
        throw new AssertionError("락을 기다리는 처리가 없다");
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static java.util.function.Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
