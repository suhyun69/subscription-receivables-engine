package com.example.subscription.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.subscription.application.ChangeStatus;
import com.example.subscription.subscription.application.ScheduledChange;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

/** 예약 취소와 적용의 경합. 두 처리는 서로 다른 연결을 쓴다. */
class ChangeRaceTest extends SubscriptionTestSupport {

    /** 적용할 예약을 읽은 뒤에 취소가 먼저 끝나는 순서다(R01_bad_applystale). */
    @Test
    @TlaInvariant("R01.R01_04_AppliedOnceUnlessCancelled")
    void R01_04_적용하려고_읽은_뒤에_취소되면_적용하지_않는다() throws Exception {
        assertThat(race(true)).isEqualTo(ChangeStatus.WITHDRAWN);
    }

    @Test
    @TlaInvariant("R01.R01_04_AppliedOnceUnlessCancelled")
    void R01_04_취소를_기다리는_동안_적용되면_취소되지_않는다() throws Exception {
        assertThat(race(false)).isEqualTo(ChangeStatus.APPLIED);
    }

    @RepeatedTest(10)
    @TlaInvariant("R01.R01_04_AppliedOnceUnlessCancelled")
    void R01_04_취소와_적용이_동시에_일어나면_하나만_성립한다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange change = schedule(id, cancel());
        clock.moveTo(NEXT);
        var barrier = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var withdrawn = CompletableFuture.supplyAsync(() -> {
                await(barrier);
                return withdraw(id, change);
            }, pool);
            var first = CompletableFuture.runAsync(() -> {
                await(barrier);
                changes.applyDue(id, NEXT);
            }, pool);
            var second = CompletableFuture.runAsync(() -> {
                await(barrier);
                changes.applyDue(id, NEXT);
            }, pool);
            CompletableFuture.allOf(withdrawn, first, second).get(20, TimeUnit.SECONDS);
            assertOnlyOne(id, change, withdrawn.join());
        }
    }

    @RepeatedTest(10)
    @TlaInvariant("R01.R01_04_AppliedOnceUnlessCancelled")
    void R01_04_보류된_변경의_취소와_재확인이_동시에_일어나면_취소한_것은_적용되지_않는다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange held = heldAnchorChange(id);
        String digest = changes.previewHeld(id, held.id(), self).digest();
        var barrier = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var withdrawn = CompletableFuture.supplyAsync(() -> {
                await(barrier);
                return withdraw(id, held);
            }, pool);
            var reconfirmed = CompletableFuture.runAsync(() -> {
                await(barrier);
                try {
                    changes.reconfirm(id, held.id(), digest, "다시 확인", null, key(), self);
                } catch (BusinessException e) {
                    assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE);
                }
            }, pool);
            var worker = CompletableFuture.runAsync(() -> {
                await(barrier);
                changes.applyDue(id, NEXT);
            }, pool);
            CompletableFuture.allOf(withdrawn, reconfirmed, worker).get(20, TimeUnit.SECONDS);
            assertThat(find(held).status()).isEqualTo(withdrawn.join() ? ChangeStatus.WITHDRAWN : ChangeStatus.APPLIED);
            assertThat(queries.get(id).anchorDay()).isEqualTo(withdrawn.join() ? 2 : 15);
            assertThat(count("audit_logs", "action = 'ANCHOR_DAY_CHANGED'")).isEqualTo(withdrawn.join() ? 0 : 1);
        }
    }

    /** 고객 락을 잡아 두고 두 처리를 정한 순서로 기다리게 한 뒤 놓는다. */
    private ChangeStatus race(boolean withdrawFirst) throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        ScheduledChange change = schedule(id, plan(data.planVersion(Money.won(6_000))));
        clock.moveTo(NEXT);
        try (var pool = Executors.newFixedThreadPool(2); Connection blocker = TestPostgres.connectAsApp()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.prepareStatement("SELECT 1 FROM customer_locks WHERE customer_id = ? FOR UPDATE")) {
                lock.setObject(1, customer.value());
                lock.executeQuery();
            }
            CompletableFuture<Boolean> withdrawn = null;
            CompletableFuture<Void> applied;
            if (withdrawFirst) {
                withdrawn = CompletableFuture.supplyAsync(() -> withdraw(id, change), pool);
                awaitWaiting(1);
            }
            applied = CompletableFuture.runAsync(() -> changes.applyDue(id, NEXT), pool);
            if (!withdrawFirst) {
                awaitWaiting(1);
                withdrawn = CompletableFuture.supplyAsync(() -> withdraw(id, change), pool);
            }
            awaitWaiting(2);
            blocker.rollback();
            applied.get(20, TimeUnit.SECONDS);
            assertThat(withdrawn.get(20, TimeUnit.SECONDS)).isEqualTo(withdrawFirst);
            long terms = count("subscription_terms", "change_id = ?", change.id().value());
            assertThat(terms).isEqualTo(withdrawFirst ? 0 : 1);
        }
        return find(change).status();
    }

    private boolean withdraw(SubscriptionId id, ScheduledChange change) {
        try {
            changes.withdraw(id, change.id(), "취소", key(), self);
            return true;
        } catch (BusinessException e) {
            assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE);
            return false;
        }
    }

    private void assertOnlyOne(SubscriptionId id, ScheduledChange change, boolean withdrawn) {
        assertThat(find(change).status()).isEqualTo(withdrawn ? ChangeStatus.WITHDRAWN : ChangeStatus.APPLIED);
        assertThat(queries.get(id).status().name()).isEqualTo(withdrawn ? "ACTIVE" : "CANCELLED");
        assertThat(count("audit_logs", "action = 'SUBSCRIPTION_CANCELLED'")).isEqualTo(withdrawn ? 0 : 1);
    }

    private void awaitWaiting(int expected) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            if (count("pg_locks", "NOT granted") >= expected) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("락을 기다리는 처리가 " + expected + "개가 되지 않았다");
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
