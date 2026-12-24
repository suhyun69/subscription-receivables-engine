package com.example.subscription.finance.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import com.example.subscription.collections.application.ReceiptRegistration;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

/** 거래마다 연결이 따로인 실제 PostgreSQL에서 환불, 충당, 차지백을 겹친다. */
@IntegrationTest
@Import(LedgerScenario.class)
class RefundConcurrencyTest extends RefundFixture {

    private static final Actor COLLECTOR = new Actor("park", Set.of(Role.COLLECTION_OPERATOR), null);

    @Autowired
    ManualRefunds manual;
    @Autowired
    ReceiptRegistration registration;

    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_같은_수납의_환불_승인_둘을_동시에_실행해도_하나만_금액을_묶는다() {
        ReceiptId receipt = unallocated(10_000);
        List<Approval> approved = List.of(approved(receipt, 6_000), approved(receipt, 6_000));
        List<ApprovalStatus> results = concurrently(2, i -> execute(approved.get(i)));
        assertThat(results).containsExactlyInAnyOrder(ApprovalStatus.EXECUTED, ApprovalStatus.STALE);
        assertThat(refunds.findByReceipt(receipt)).hasSize(1);
        assertReceipt(receipt, 0, 0, 6_000);
    }

    /** 충당이 저장되기 전에 같은 돈의 환불을 실행한다. */
    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_앞선_충당이_끝나기를_기다린_환불은_다시_승인받아야_한다() throws Exception {
        ReceiptId receipt = unallocated(10_000);
        ReceivableId target = scenario.opened(customer, 10_000);
        Approval approval = approved(receipt, 6_000);
        var waiting = new CompletableFuture<ApprovalStatus>();
        operations.execute(new OperationCommand(OperationType.ALLOCATE, key(), "충당", KIM, customer, null, "충당"),
                AllocationId.class, context -> {
                    var id = settlement.allocate(context, receipt, target, Money.won(6_000), "충당");
                    waiting.completeAsync(() -> execute(approval), pool);
                    awaitBlocked();
                    return id;
                });
        assertThat(waiting.get(10, TimeUnit.SECONDS)).isEqualTo(ApprovalStatus.STALE);
        assertReceipt(receipt, 0, 6_000, 0);
    }

    /** 결과를 모르는 환불이 있는 동안 여러 담당자가 같은 돈을 쓰려 한다. 풀리는 순간과 겹쳐도 두 번 쓰이지 않는다. */
    @RepeatedTest(3)
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_결과를_확인하는_순간과_겹친_충당은_확정된_결과에_따라서만_성립한다() {
        ReceiptId receipt = unallocated(10_000);
        ReceivableId target = scenario.opened(customer, 10_000);
        sent(receipt, 10_000, Behavior.DECLINE_THEN_LOSE_RESPONSE);
        List<String> results = concurrently(6, i -> {
            if (i < 2) {
                processor.checkUnresolved();
                return "CHECKED";
            }
            return outcome(() -> allocate(receipt, target, 10_000));
        });
        assertThat(results.stream().filter("DONE"::equals).count()).isLessThanOrEqualTo(1);
        assertThat(results).isSubsetOf("CHECKED", "DONE", ErrorCode.BALANCE_CHANGED.name());
        assertReceipt(receipt, 0, results.contains("DONE") ? 10_000 : 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_FAILED");
    }

    @RepeatedTest(3)
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_여러_프로세스가_같은_환불을_집어도_한_번만_보내고_한_번만_반영한다() {
        ReceiptId receipt = unallocated(10_000);
        Refund refund = requested(receipt, 10_000);
        concurrently(4, i -> {
            processor.sendRequested();
            return i;
        });
        verify(provider, times(1)).refund(any());
        assertThat(now(refund).status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertReceipt(receipt, 10_000, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
    }

    @RepeatedTest(3)
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_조회와_웹훅이_동시에_같은_결과를_알려도_한_번만_반영한다() {
        ReceiptId receipt = unallocated(10_000);
        Refund refund = sent(receipt, 10_000, Behavior.APPROVE_THEN_LOSE_RESPONSE);
        concurrently(6, i -> {
            if (i % 2 == 0) {
                processor.checkUnresolved();
            } else {
                assertThat(refundResult(refund.requestKey())).isEqualTo(Outcome.PROCESSED);
            }
            return i;
        });
        assertReceipt(receipt, 10_000, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
    }

    /** 멈춘 줄 알았던 프로세스가 살아 있어 이어받은 프로세스와 함께 보낸다. */
    @Test
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_늦게_깨어난_프로세스의_응답과_이어받은_프로세스의_응답이_겹쳐도_한_번만_환불한다() {
        ReceiptId receipt = unallocated(10_000);
        Refund claimed = processor.claim(requested(receipt, 10_000));
        clock.advance(Duration.ofMinutes(5));
        processor.checkUnresolved();
        processor.apply(claimed, provider.findRefund(claimed.requestKey()));
        assertThat(provider.approvedCount()).isEqualTo(1);
        assertReceipt(receipt, 10_000, 0, 0);
        assertThat(events("REFUND")).containsExactly("REFUND_SUCCEEDED");
    }

    @RepeatedTest(3)
    @TlaInvariant("R07.R07_04_ReturnedNotAllocated")
    void R07_04_같은_차지백이_동시에_여러_번_와도_채권은_한_번만_되살아난다() {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        assertThat(concurrently(6, i -> chargeback("pg-1", "cb-1", 4_000))).containsOnly(Outcome.PROCESSED);
        assertReceipt(receipt, 4_000, 6_000, 0);
        assertReceivable(receivable, 10_000, 6_000);
    }

    /** 어느 쪽이 먼저든 반환액, 충당액, 묶은 금액의 합이 받은 금액을 넘지 않는다. */
    @RepeatedTest(3)
    @TlaInvariant({"R07.R07_04_ReturnedNotAllocated", "R07.R07_08_UnresolvedRefundReserved"})
    void R07_04_환불_전송과_차지백이_겹쳐도_받은_금액을_넘게_돌려주지_않는다() {
        ReceiptId receipt = unallocated(10_000);
        String original = receipts.get(receipt).externalTxnId();
        requested(receipt, 7_000);
        concurrently(2, i -> {
            if (i == 0) {
                processor.sendRequested();
            } else {
                chargeback(original, "cb-1", 7_000);
            }
            return i;
        });
        long approved = provider.approvedCount();
        assertThat(approved).isLessThanOrEqualTo(1);
        assertReceipt(receipt, approved * 7_000, 0, approved == 1 ? 0 : 7_000);
        verify(cases, times(1)).open(any(), any(), any(), any(), any(), any());
    }

    /** R07_bad_cancelheld의 경합: 환불하려고 금액을 묶는 순간과 수납 취소가 겹친다. */
    @RepeatedTest(3)
    @TlaInvariant({"R07.R07_08_UnresolvedRefundReserved", "R07.R07_04_ReturnedNotAllocated"})
    void R07_08_환불과_수납_취소를_동시에_실행해도_하나만_되고_받은_금액을_넘게_빠지지_않는다() {
        ReceiptId receipt = unallocatedDeposit(10_000);
        List<Approval> approved = List.of(approved(receipt, 6_000), approvedReversal(receipt));
        List<ApprovalStatus> results = concurrently(2, i -> execute(approved.get(i)));
        assertThat(results).containsExactlyInAnyOrder(ApprovalStatus.EXECUTED, ApprovalStatus.STALE);
        boolean cancelled = results.getLast() == ApprovalStatus.EXECUTED;
        assertReceipt(receipt, cancelled ? 10_000 : 0, 0, cancelled ? 0 : 6_000);
        assertThat(refunds.findByReceipt(receipt)).hasSize(cancelled ? 0 : 1);
    }

    @RepeatedTest(3)
    @TlaInvariant("R07.R07_08_UnresolvedRefundReserved")
    void R07_08_같은_송금_결과와_실패를_동시에_등록해도_한_번만_반영한다() {
        ReceiptId receipt = unallocatedDeposit(10_000);
        Refund refund = requested(receipt, 6_000);
        List<String> results = concurrently(6, i -> outcome(() -> {
            if (i < 4) {
                manual.transferred(refund.id(), "t-1", "slip", clock.instant(), key(), KIM);
            } else {
                manual.failed(refund.id(), "계좌 오류", key(), KIM);
            }
        }));
        assertThat(results).isSubsetOf("DONE", ErrorCode.INVALID_STATE.name());
        // 실패가 먼저 등록됐어도 풀린 돈이 남아 있으므로 송금한 결과로 끝난다(Q51).
        assertThat(now(refund).status()).isEqualTo(RefundStatus.SUCCEEDED);
        assertReceipt(receipt, 6_000, 0, 0);
        assertThat(events("REFUND_SUCCEEDED")).hasSize(1);
    }

    /** R03_bad_reregistertwice의 경합. 서로 다른 고객으로 다시 등록하면 고객 락이 겹치지 않는다. */
    @RepeatedTest(3)
    @TlaInvariant("R03.R03_05_TransactionOnce")
    void R03_05_취소한_입금을_서로_다른_고객으로_동시에_다시_등록해도_하나만_저장된다() {
        ReceiptId cancelled = deposited("txn", 10_000, scenario.opened(customer, 0));
        reversed(cancelled);
        List<CustomerId> owners = List.of(CustomerId.newId(), CustomerId.newId(), CustomerId.newId());
        List<String> results = concurrently(3, i -> outcome(() -> registration.registerAgain(cancelled,
                bank(owners.get(i), "txn", 10_000), "고객 정정", key(), COLLECTOR)));
        assertThat(results).containsExactlyInAnyOrder("DONE", ErrorCode.INVALID_STATE.name(), ErrorCode.INVALID_STATE.name());
        assertThat(jdbc.sql("SELECT count(*) FROM receipts WHERE external_txn_id = 'txn'").query(Long.class).single()).isEqualTo(2);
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

    private static String outcome(Runnable action) {
        try {
            action.run();
            return "DONE";
        } catch (BusinessException e) {
            return e.code().name();
        }
    }

    /** 다른 연결이 락을 기다리기 시작할 때까지 기다린다. 기다리지 않으면 거래가 겹치지 않은 것이라 실패한다. */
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
