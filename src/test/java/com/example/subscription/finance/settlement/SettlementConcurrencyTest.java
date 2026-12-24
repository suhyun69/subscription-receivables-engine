package com.example.subscription.finance.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/** 거래마다 연결이 따로인 실제 PostgreSQL에서 거래를 겹친다. */
@IntegrationTest
@Import(LedgerScenario.class)
class SettlementConcurrencyTest extends SettlementFixture {

    private static final String DONE = "DONE";

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    @Test
    @TlaInvariant("R03.R03_05_TransactionOnce")
    void R03_05_같은_외부_거래를_동시에_여러_번_반영해도_수납과_충당은_하나다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        List<ReceiptId> cards = concurrently(8, i -> cardPaid("pg-1", 3_000, receivable));
        assertThat(cards).containsOnly(cards.getFirst());
        List<Boolean> deposits = concurrently(8, i -> deposit("txn", 2_000, receivable).created());
        assertThat(deposits).containsOnlyOnce(true);

        assertThat(count("receipts")).isEqualTo(2);
        assertThat(count("allocations")).isEqualTo(2);
        assertThat(balance(receivable)).isEqualTo(5_000);
        assertConsistent();
    }

    /** 앞선 반영이 저장되기 전에 같은 결과가 또 온다. */
    @Test
    @TlaInvariant("R03.R03_05_TransactionOnce")
    void R03_05_앞선_반영이_끝나기_전에_온_같은_결제는_기다렸다가_그_수납을_돌려받는다() throws Exception {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        var receipt = money(customer, NewReceipt.Method.CARD, "pg-1", 3_000);
        var second = new CompletableFuture<ReceiptId>();
        ReceiptId first = operations.execute(new OperationCommand(OperationType.RESOLVE_PAYMENT, key(), receipt, PAYMENT,
                customer, BusinessTime.dateOf(RECEIVED_AT), null), ReceiptId.class, context -> {
                    ReceiptId id = settlement.settleConfirmedPayment(context, receipt, receivable);
                    pool.execute(() -> complete(second, () -> cardPaid("pg-1", 3_000, receivable)));
                    awaitBlocked();
                    return id;
                });
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(first);
        assertThat(balance(receivable)).isEqualTo(7_000);
        assertConsistent();
    }

    @Test
    @TlaInvariant("R03.R03_07_MoneyKept")
    void UAT_10_R03_07_결제와_입금이_동시에_확인돼도_받은_돈은_모두_남고_채권은_0원까지만_준다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        concurrently(8, i -> i % 2 == 0 ? cardPaid("pg-" + i, 10_000, receivable)
                : deposit("txn-" + i, 3_000, receivable).state().receipt().id());
        assertThat(balance(receivable)).isZero();
        assertThat(jdbc.sql("SELECT sum(gross)::bigint FROM receipts").query(Long.class).single()).isEqualTo(52_000);
        assertThat(jdbc.sql("SELECT sum(gross - allocated)::bigint FROM receipts").query(Long.class).single()).isEqualTo(42_000);
        assertConsistent();
    }

    /** 두 담당자가 같은 미수잔액을 본 뒤 서로 다른 수납을 충당한다(R08_bad_stalecheck). */
    @Test
    @TlaInvariant({"R08.R08_05_NeverBelowZero", "R05.R05_04_AppliedIsSumOfReceipts"})
    void R08_05_두_담당자가_같은_채권에_동시에_충당하면_잔액을_넘는_쪽은_거부된다() {
        ReceivableId receivable = scenario.opened(customer, 3_000);
        List<ReceiptId> money = IntStream.range(0, 2).mapToObj(i -> data.receipt(customer, Money.won(2_000))).toList();
        List<String> results = concurrently(2, i -> outcome(() -> allocate(money.get(i), receivable, 2_000)));
        assertThat(results).containsExactlyInAnyOrder(DONE, ErrorCode.BALANCE_CHANGED.name());
        assertThat(balance(receivable)).isEqualTo(1_000);
        assertConsistent();
    }

    /** 담당자가 미수 3,000원을 보고 충당하는 사이 먼저 시작한 결제가 2,000원을 가져간다. */
    @Test
    @TlaInvariant("R08.R08_05_NeverBelowZero")
    void R08_05_앞선_충당이_끝나기를_기다린_충당은_줄어든_잔액으로_다시_판단한다() throws Exception {
        ReceivableId receivable = scenario.opened(customer, 3_000);
        ReceiptId id = data.receipt(customer, Money.won(3_000));
        var receipt = money(customer, NewReceipt.Method.CARD, "pg-1", 2_000);
        var second = new CompletableFuture<String>();
        scenario.run(customer, null, context -> {
            ReceiptId card = settlement.settleConfirmedPayment(context, receipt, receivable);
            pool.execute(() -> complete(second, () -> outcome(() -> allocate(id, receivable, 3_000))));
            awaitBlocked();
            return card;
        });
        assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(ErrorCode.BALANCE_CHANGED.name());
        assertThat(balance(receivable)).isEqualTo(1_000);
        assertThat(receipts.get(id).allocated()).isEqualTo(Money.ZERO);
        assertConsistent();
    }

    @Test
    @TlaInvariant({"R08.R08_05_NeverBelowZero", "R05.R05_05_WithinReceipt"})
    void R08_05_두_담당자가_같은_수납을_동시에_충당하면_받은_금액을_넘는_쪽은_거부된다() {
        List<ReceivableId> targets = IntStream.range(0, 6).mapToObj(i -> scenario.opened(customer, 2_000)).toList();
        ReceiptId id = data.receipt(customer, Money.won(5_000));
        List<String> results = concurrently(6, i -> outcome(() -> allocate(id, targets.get(i), 2_000)));
        assertThat(results).filteredOn(DONE::equals).hasSize(2);
        assertThat(results).filteredOn(ErrorCode.BALANCE_CHANGED.name()::equals).hasSize(4);
        assertThat(receipts.get(id).available()).isEqualTo(Money.won(1_000));
        assertConsistent();
    }

    @Test
    @TlaInvariant("R05.R05_07_CancelWithinOriginal")
    void R05_07_같은_충당을_동시에_모두_취소해도_채권은_한_번만_되살아난다() {
        ReceivableId receivable = scenario.opened(customer, 3_000);
        AllocationId original = allocate(data.receipt(customer, Money.won(3_000)), receivable, 3_000).allocations().getFirst().id();
        List<String> results = concurrently(6, i -> outcome(() -> reverse(original, null)));
        assertThat(results).containsOnlyOnce(DONE);
        assertThat(results).filteredOn(ErrorCode.BALANCE_CHANGED.name()::equals).hasSize(5);
        assertThat(balance(receivable)).isEqualTo(3_000);
        assertConsistent();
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
        } catch (SQLException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError("다른 거래가 락을 기다리지 않는다");
    }
}
