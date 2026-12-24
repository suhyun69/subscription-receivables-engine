package com.example.subscription.collections.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptLedger.Recorded;
import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** 거래마다 연결이 따로인 실제 PostgreSQL에서 두 거래를 겹친다. */
@IntegrationTest
class ReceiptConcurrencyTest extends LedgerFixture {

    private static final String DONE = "DONE";

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    @Test
    @TlaInvariant("R05.R05_01_ReceiptHasEvidence")
    void R05_01_같은_외부_거래를_동시에_등록해도_수납은_하나다() {
        List<Recorded> results = concurrently(8, i -> record(null, deposit(null, "txn", 3_000)));

        assertThat(results).extracting(Recorded::id).containsOnly(results.getFirst().id());
        assertThat(results).extracting(Recorded::created).containsOnlyOnce(true);
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(count("receipt_movements")).isEqualTo(1);
        assertConsistent(results.getFirst().id());
    }

    @Test
    @TlaInvariant("R05.R05_01_ReceiptHasEvidence")
    void R05_01_앞선_등록이_끝나기_전에_온_같은_거래는_기다렸다가_그_수납을_돌려받는다() throws Exception {
        NewReceipt receipt = deposit(null, "txn", 3_000);
        var second = new CompletableFuture<Recorded>();
        Recorded first = run(null, Recorded.class, context -> {
            Recorded recorded = ledger.record(context, receipt);
            pool.execute(() -> complete(second, () -> record(null, receipt)));
            awaitBlocked();
            return recorded;
        });
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(new Recorded(first.id(), false));
        assertThat(count("receipts")).isEqualTo(1);
    }

    /** 두 담당자가 화면에서 미충당 3,000원을 함께 본 뒤 2,000원씩 충당한다(R05_bad_staleread). */
    @Test
    @TlaInvariant("R05.R05_05_WithinReceipt")
    void R05_05_두_담당자가_같은_금액을_보고_동시에_충당하면_한도를_넘는_쪽은_거부된다() throws Exception {
        ReceiptId id = received(customer, 3_000);
        ReceivableId a = data.receivable(customer, Money.won(2_000));
        ReceivableId b = data.receivable(customer, Money.won(2_000));
        assertThat(receipts.get(id).available()).isEqualTo(Money.won(3_000));

        var second = new CompletableFuture<String>();
        run(customer, context -> {
            ledger.allocate(context, id, a, Money.won(2_000), "사유");
            pool.execute(() -> complete(second, () -> outcome(() -> allocate(id, b, 2_000))));
            awaitBlocked();
        });
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ErrorCode.BALANCE_CHANGED.name());
        assertThat(receipts.get(id).allocated()).isEqualTo(Money.won(2_000));
        assertConsistent(id);
    }

    @Test
    @TlaInvariant("R05.R05_05_WithinReceipt")
    void R05_05_여러_거래가_한꺼번에_충당해도_받은_금액까지만_성공한다() {
        ReceiptId id = received(customer, 3_000);
        ReceivableId receivable = data.receivable(customer, Money.won(9_000));
        List<String> results = concurrently(8, i -> outcome(() -> allocate(id, receivable, 1_000)));
        assertThat(results).filteredOn(DONE::equals).hasSize(3);
        assertThat(results).filteredOn(ErrorCode.BALANCE_CHANGED.name()::equals).hasSize(5);
        assertThat(receipts.get(id).available()).isEqualTo(Money.ZERO);
        assertConsistent(id);
    }

    @Test
    @TlaInvariant("R05.R05_07_CancelWithinOriginal")
    void R05_07_같은_충당을_동시에_취소해도_누계가_원래_금액을_넘지_않는다() {
        ReceiptId id = received(customer, 3_000);
        AllocationId original = allocate(id, data.receivable(customer, Money.won(3_000)), 3_000);
        List<String> results = concurrently(6, i -> outcome(() -> reverse(original, 2_000)));
        assertThat(results).containsOnlyOnce(DONE);
        assertThat(results).filteredOn(ErrorCode.BALANCE_CHANGED.name()::equals).hasSize(5);
        assertThat(receipts.allocation(original).effective()).isEqualTo(Money.won(1_000));
        assertConsistent(id);
    }

    @Test
    @TlaInvariant("R05.R05_06_CustomerKnown")
    void R05_06_두_고객으로_동시에_정하면_하나만_정해진다() throws Exception {
        ReceiptId id = received(null, 3_000);
        var other = CustomerId.newId();
        var second = new CompletableFuture<String>();
        run(customer, context -> {
            ledger.identify(context, id, customer);
            // 다른 고객이라 고객 락으로는 막히지 않고 수납 락에서 기다린다.
            pool.execute(() -> complete(second, () -> outcome(() -> run(other, c -> ledger.identify(c, id, other)))));
            awaitBlocked();
        });
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ErrorCode.INVALID_STATE.name());
        assertThat(receipts.get(id).customerId()).isEqualTo(customer);
    }

    /** 은행이 돈을 되돌려 가는 거래는 고객을 모른 채 시작했고, 그 사이 담당자가 고객을 정해 충당한다. */
    @Test
    @TlaInvariant("R05.R05_05_WithinReceipt")
    void R05_05_고객을_모르는_수납의_반환과_고객_확인_뒤_충당이_겹쳐도_한도를_지킨다() throws Exception {
        ReceiptId id = received(null, 3_000);
        ReceivableId receivable = data.receivable(customer, Money.won(3_000));
        var allocating = new CompletableFuture<String>();
        run(null, context -> {
            ledger.confirmReturn(context, id, returned(ReturnKind.CANCELLATION, 2_000, "c-1", null));
            pool.execute(() -> complete(allocating, () -> outcome(() -> run(customer, c -> {
                ledger.identify(c, id, customer);
                ledger.allocate(c, id, receivable, Money.won(3_000), "사유");
            }))));
            awaitBlocked();
        });
        assertThat(allocating.get(10, TimeUnit.SECONDS)).isEqualTo(ErrorCode.BALANCE_CHANGED.name());
        assertThat(receipts.get(id).returned()).isEqualTo(Money.won(2_000));
        assertConsistent(id);
    }

    @Test
    void 같은_반환을_동시에_받아도_한_번만_빠진다() {
        ReceiptId id = received(customer, 3_000);
        List<Boolean> results = concurrently(6, i -> run(customer, Boolean.class,
                context -> ledger.confirmReturn(context, id, returned(ReturnKind.CHARGEBACK, 1_000, "cb-1", null))));
        assertThat(results).containsOnlyOnce(true);
        assertThat(receipts.get(id).returned()).isEqualTo(Money.won(1_000));
        assertConsistent(id);
    }

    private <T> List<T> concurrently(int threads, IntFunction<T> task) {
        var start = new CountDownLatch(1);
        var futures = IntStream.range(0, threads).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
            try {
                start.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return task.apply(i);
        }, pool)).toList();
        start.countDown();
        return futures.stream().map(future -> future.orTimeout(30, TimeUnit.SECONDS).join()).toList();
    }

    /** 업무 규칙으로 거부되면 그 코드, 아니면 {@link #DONE}. 다른 예외는 그대로 던진다. */
    private static String outcome(Runnable action) {
        try {
            action.run();
            return DONE;
        } catch (BusinessException e) {
            return e.code().name();
        }
    }

    private static <T> void complete(CompletableFuture<T> future, java.util.function.Supplier<T> action) {
        try {
            future.complete(action.get());
        } catch (Throwable e) {
            future.completeExceptionally(e);
        }
    }

    /** 다른 연결이 락을 기다리기 시작할 때까지 기다린다. 끝내 기다리지 않으면 거래가 겹치지 않은 것이라 실패한다. */
    private static void awaitBlocked() {
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            for (int i = 0; i < 200; i++) {
                try (var rows = statement.executeQuery("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'""")) {
                    rows.next();
                    if (rows.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(25);
            }
        } catch (java.sql.SQLException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError("다른 거래가 락을 기다리지 않는다");
    }
}
