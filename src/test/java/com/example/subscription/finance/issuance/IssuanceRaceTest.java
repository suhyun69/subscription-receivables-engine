package com.example.subscription.finance.issuance;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.issuance.CycleIssuance.IssuedCycle;
import com.example.subscription.finance.issuance.ImmediateUpgrade.UpgradeRequest;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 작업 프로세스 여러 개가 같은 회차를 처리한다. 저마다 다른 DB 연결을 쓴다. */
class IssuanceRaceTest extends IssuanceTestSupport {

    @Autowired
    ImmediateUpgrade upgrades;

    /** 둘 다 원본이 없는 것을 본 뒤에 저장하는 순서다(R03_bad_checktheninsert). */
    @Test
    @TlaInvariant("R03.R03_02_OneOriginal")
    void R03_02_두_작업이_모두_원본이_없음을_본_뒤에_확정해도_원본은_하나다() throws Exception {
        SubscriptionId id = start();
        Subscription seen = subscriptions.get(id);
        try (var pool = Executors.newFixedThreadPool(2); Connection blocker = TestPostgres.connectAsApp()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT 1 FROM customer_locks WHERE customer_id = ? FOR UPDATE")) {
                lock.setObject(1, customer.value());
                lock.executeQuery();
            }
            Future<IssuedCycle> first = pool.submit(() -> issuance.issue(seen));
            Future<IssuedCycle> second = pool.submit(() -> issuance.issue(seen));
            awaitWaitingConnections(2);
            blocker.rollback();
            assertThat(first.get(20, TimeUnit.SECONDS)).isEqualTo(second.get(20, TimeUnit.SECONDS));
        }
        assertOneOriginalPerCycle(id, 1);
    }

    @RepeatedTest(10)
    @TlaInvariant({"R03.R03_02_OneOriginal", "R02.R02_10_NoGapNoDuplicate"})
    void R03_02_여러_작업이_밀린_회차를_동시에_따라잡아도_빠지거나_두_번_확정된_회차가_없다() throws Exception {
        clock.moveTo(LocalDate.of(2026, 1, 31));
        SubscriptionId id = start();
        clock.moveTo(LocalDate.of(2026, 5, 31));
        together(3, () -> {
            issuance.issueDue();
            return null;
        });
        // 다른 작업과 겹쳐 물러난 회차가 있으면 다음 실행이 이어서 한다.
        issuance.issueDue();

        assertOneOriginalPerCycle(id, 5);
        assertThat(finalized(id)).extracting(cycle -> cycle.plan().period().start()).containsExactly(
                LocalDate.of(2026, 1, 31), LocalDate.of(2026, 2, 28), LocalDate.of(2026, 3, 31),
                LocalDate.of(2026, 4, 30), LocalDate.of(2026, 5, 31));
    }

    @RepeatedTest(5)
    @TlaInvariant("R02.R02_05_ChangeRecordedOnce")
    void R02_05_같은_업그레이드를_동시에_두_번_요청해도_추가_청구는_하나다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        var request = new UpgradeRequest(premium, digest(id, premium), null);
        List<Boolean> applied = together(2, () -> {
            try {
                upgrades.upgrade(id, request, "올리기", key(), self);
                return true;
            } catch (BusinessException e) {
                // 요금제가 이미 바뀌어 차액이 없거나 확인한 결과와 다르다.
                assertThat(e.code()).isIn(ErrorCode.PREVIEW_STALE, ErrorCode.INVALID_REQUEST);
                return false;
            }
        });
        assertThat(applied).containsExactlyInAnyOrder(true, false);
        assertThat(count("invoices", "kind = 'DEBIT_NOTE'")).isEqualTo(1);
        assertThat(count("plan_change_settlements", "true")).isEqualTo(1);
        assertThat(receivable(id, 1).balance()).isEqualTo(Money.won(12_000));
    }

    private void assertOneOriginalPerCycle(SubscriptionId id, int expected) {
        assertThat(finalized(id)).hasSize(expected);
        assertThat(count("invoices", "true")).isEqualTo(expected);
        assertThat(count("receivables", "balance = 10000")).isEqualTo(expected);
        assertThat(count("receivable_movements", "kind = 'ORIGIN'")).isEqualTo(expected);
        assertThat(events("INVOICE_ISSUED")).isEqualTo(expected);
    }

    private static <T> List<T> together(int threads, Callable<T> work) throws Exception {
        var barrier = new CyclicBarrier(threads);
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> running = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                running.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return work.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : running) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private void awaitWaitingConnections(int expected) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (jdbc.sql("SELECT count(DISTINCT pid) FROM pg_locks WHERE NOT granted").query(Long.class).single() >= expected) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("락을 기다리는 연결이 " + expected + "개가 되지 않았다");
    }
}
