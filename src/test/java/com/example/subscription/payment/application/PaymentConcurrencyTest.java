package com.example.subscription.payment.application;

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
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.port.PaymentProvider.ChargeRequest;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;

/** 거래마다 연결이 따로인 실제 PostgreSQL에서 작업 프로세스 여럿을 겹친다. */
@IntegrationTest
@Import(LedgerScenario.class)
class PaymentConcurrencyTest extends PaymentFixture {

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    @Test
    @TlaInvariant("R03.R03_04_OneUnresolvedAttempt")
    void R03_04_여러_작업이_동시에_실행돼도_채권마다_한_번만_출금한다() {
        card();
        List<ReceivableId> ids = IntStream.range(0, 5).mapToObj(i -> opened(10_000)).toList();
        concurrently(8, i -> {
            processor.collectDue();
            return true;
        });
        assertThat(provider.approvedCount()).isEqualTo(5);
        assertThat(count("receipts")).isEqualTo(5);
        assertThat(ids).allSatisfy(id -> {
            assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
            assertThat(collection(id).attemptsSent()).isEqualTo(1);
        });
    }

    @Test
    void 준비된_같은_결제를_여러_작업이_집어도_하나만_보내기로_저장한다() {
        card();
        ReceivableId id = opened(10_000);
        AttemptId attempt = transactions.prepare(id).attempt();
        List<Boolean> sent = concurrently(8, i -> {
            try {
                return transactions.dispatch(attempt);
            } catch (NothingToDo e) {
                return false;
            }
        });
        assertThat(sent).containsOnlyOnce(true);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
    }

    /** 보내기로 저장하려는 거래가 앞선 입금을 기다렸다가 줄어든 잔액으로 다시 판단한다. */
    @Test
    @TlaInvariant("R04.R04_07_NoSendWhenNothingToCollect")
    void R04_07_입금이_저장되는_사이에_보내려던_결제는_기다렸다가_취소된다() throws Exception {
        card();
        ReceivableId id = opened(10_000);
        AttemptId attempt = transactions.prepare(id).attempt();
        var dispatched = new CompletableFuture<Boolean>();
        in(context -> {
            settlement.settleConfirmedPayment(context, new NewReceipt(customer,
                    NewReceipt.Method.BANK_TRANSFER, "bank", "account-1", key(), "입금자",
                    "proof", time.now(), Money.won(10_000)), id);
            pool.execute(() -> {
                try {
                    dispatched.complete(transactions.dispatch(attempt));
                } catch (Throwable e) {
                    dispatched.completeExceptionally(e);
                }
            });
            awaitBlocked();
        });
        assertThat(dispatched.get(10, TimeUnit.SECONDS)).isFalse();
        assertThat(attempts(id)).containsExactly(AttemptStatus.CANCELLED_UNSENT);
        assertThat(provider.approvedCount()).isZero();
    }

    @Test
    void 조회와_웹훅과_재전송이_겹쳐도_출금과_수납은_하나다() {
        card();
        ReceivableId id = opened(10_000);
        provider.willRespond(Behavior.LOSE_REQUEST);
        processor.collectDue();
        String requestKey = last(id).requestKey();
        concurrently(8, i -> {
            if (i % 2 == 0) {
                processor.verifyUnresolved();
            } else {
                processor.receive(requestKey);
            }
            return true;
        });
        processor.verifyUnresolved();
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(count("allocations")).isEqualTo(1);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
        assertThat(status(id)).isEqualTo(CollectionStatus.CLOSED);
    }

    @Test
    void 고객의_직접_납부와_자동결제가_겹쳐도_한_번만_출금한다() {
        card();
        ReceivableId id = opened(10_000);
        String sameRequest = key();
        concurrently(8, i -> {
            try {
                switch (i % 4) {
                    case 0 -> payments.pay(id, sameRequest, me);
                    case 1 -> payments.pay(id, key(), me);
                    default -> processor.collectDue();
                }
            } catch (BusinessException e) {
                // 먼저 보낸 결제가 있으면 거부된다.
            }
            return true;
        });
        processor.verifyUnresolved();
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertThat(balance(id)).isZero();
        assertThat(sent(id)).isEqualTo(1);
        assertThat(collection(id).attemptsSent()).isEqualTo(last(id).direct() ? 0 : 1);
    }

    /** 회수를 중단하는 거래가 끝나기를 기다렸다가 다시 판단한다. */
    @Test
    @TlaInvariant("R04.R04_07_NoSendWhenNothingToCollect")
    void R04_07_회수를_중단하는_사이에_온_직접_납부는_기다렸다가_거부된다() throws Exception {
        card();
        ReceivableId id = opened(10_000);
        var paid = new CompletableFuture<Object>();
        in(context -> {
            schedule.stop(context, id, "상각");
            pool.execute(() -> {
                try {
                    paid.complete(payments.pay(id, key(), me));
                } catch (Throwable e) {
                    paid.complete(e);
                }
            });
            awaitBlocked();
        });
        assertThat(paid.get(10, TimeUnit.SECONDS)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
        assertThat(attempts(id)).isEmpty();
        assertThat(provider.approvedCount()).isZero();
    }

    @Test
    void 정지하려는_사이에_미수를_내면_정지하지_않는다() throws Exception {
        ReceivableId id = opened(10_000);
        processor.collectDue();
        on(8);
        var suspended = new CompletableFuture<Object>();
        in(context -> {
            settlement.settleConfirmedPayment(context, new NewReceipt(customer, NewReceipt.Method.BANK_TRANSFER, "bank",
                    "account-1", key(), "입금자", "proof", time.now(), Money.won(10_000)), id);
            pool.execute(() -> {
                try {
                    transactions.suspendIfMethodWaitOver(id);
                    suspended.complete("정지함");
                } catch (Throwable e) {
                    suspended.complete(e);
                }
            });
            awaitBlocked();
        });
        assertThat(suspended.get(10, TimeUnit.SECONDS)).isInstanceOf(NothingToDo.class);
        assertThat(subscriptionStatus(id)).isEqualTo("ACTIVE");
    }

    @Test
    void 여러_작업이_동시에_확인해도_이용정지는_한_번만_판단한다() {
        ReceivableId id = opened(10_000);
        processor.collectDue();
        on(8);
        concurrently(8, i -> {
            processor.suspendUnpaidWaitingForMethod();
            return true;
        });
        assertThat(subscriptionStatus(id)).isEqualTo("SUSPENDED");
        assertThat(count("audit_logs WHERE action = 'PAYMENT_METHOD_WAIT_ENDED'")).isEqualTo(1);
    }

    /** 등록하는 여러 요청과 결제사의 알림이 겹친다. 시도의 행이 남아 있지 않은 경우다. */
    @Test
    void 사라진_결제를_동시에_등록해도_수납은_하나다() {
        card();
        ReceivableId id = opened(10_000);
        String lost = id + "-1";
        provider.charge(new ChargeRequest(lost, "tok", Money.won(10_000)));
        in(gate::turnOff);
        List<Boolean> created = concurrently(8, i -> {
            if (i == 0) {
                processor.receive(lost);
                return false;
            }
            return lostPayments.register(id, lost, null, "복원", key(), LedgerScenario.KIM).created();
        });
        assertThat(created).containsOnlyOnce(true);
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(attempts(id)).containsExactly(AttemptStatus.SUCCEEDED);
        assertThat(collection(id).attemptsSent()).isEqualTo(1);
        assertThat(balance(id)).isZero();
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
