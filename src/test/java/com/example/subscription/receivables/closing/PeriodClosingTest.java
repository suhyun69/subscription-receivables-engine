package com.example.subscription.receivables.closing;

import static com.example.subscription.receivables.LedgerScenario.KIM;
import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.receivables.closing.PeriodClosing.ClosedPeriod;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
@Import(LedgerScenario.class)
class PeriodClosingTest {

    private static final YearMonth FEBRUARY = YearMonth.of(2026, 2);
    private static final LocalDate FEB_27 = LocalDate.of(2026, 2, 27);
    private static final LocalDate MAR_1 = LocalDate.of(2026, 3, 1);

    private final CustomerId customer = CustomerId.newId();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @Autowired
    PeriodClosing closing;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    ReceivableLedger ledger;
    @Autowired
    ReceivableQueries queries;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    /** 잘못된 설계 postoriginal: 늦게 확인된 거래를 마감된 날짜에 넣는다. */
    @Test
    @TlaInvariant("R08.R08_04_ClosedPeriodFrozen")
    void R08_04_마감된_날짜의_늦은_거래는_다음_열린_날짜에_넣고_발생일을_남긴다() {
        var id = scenario.opened(customer, 10_000);
        var beforeClose = scenario.allocate(customer, id, 1_000, FEB_27);
        assertThat(beforeClose.postingDate()).isEqualTo(FEB_27);
        Money february = queries.balanceAsOf(id, FEBRUARY.atEndOfMonth(), clock.instant());

        close(FEBRUARY);
        var late = scenario.allocate(customer, id, 2_000, FEB_27);
        assertThat(late.occurredOn()).isEqualTo(FEB_27);
        assertThat(late.postingDate()).isEqualTo(MAR_1);
        assertThat(late.reason()).isEqualTo("정정 사유");
        assertThat(scenario.allocate(customer, id, 1, null).postingDate()).isEqualTo(LocalDate.of(2026, 3, 2));
        assertThat(queries.balanceAsOf(id, FEBRUARY.atEndOfMonth(), clock.instant())).isEqualTo(february);
    }

    @Test
    void 끝난_달을_한_달씩_이어서_한_번만_마감한다() {
        assertThatThrownBy(() -> close(YearMonth.of(2026, 3))).satisfies(is(ErrorCode.INVALID_STATE));
        ClosedPeriod closed = close(FEBRUARY);
        assertThat(closed.periodEnd()).isEqualTo(LocalDate.of(2026, 2, 28));
        assertThat(closed.closedBy()).isEqualTo("kim");
        assertThatThrownBy(() -> close(FEBRUARY)).satisfies(is(ErrorCode.INVALID_STATE));
        assertThatThrownBy(() -> close(YearMonth.of(2026, 1))).satisfies(is(ErrorCode.INVALID_STATE));

        clock.moveTo(LocalDate.of(2026, 4, 30));
        assertThatThrownBy(() -> close(YearMonth.of(2026, 4))).satisfies(is(ErrorCode.INVALID_STATE));
        clock.moveTo(LocalDate.of(2026, 5, 1));
        assertThatThrownBy(() -> close(YearMonth.of(2026, 4))).satisfies(is(ErrorCode.INVALID_STATE));
        close(YearMonth.of(2026, 3));
        close(YearMonth.of(2026, 4));
        assertThat(closing.closedPeriods()).extracting(ClosedPeriod::periodStart)
                .containsExactly(LocalDate.of(2026, 4, 1), MAR_1, LocalDate.of(2026, 2, 1));
        assertThat(jdbc.sql("SELECT count(*) FROM audit_logs WHERE action = 'PERIOD_CLOSED'").query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void 재무_담당자만_마감하고_같은_요청은_같은_결과를_준다() {
        var approver = new Actor("lee", Set.of(Role.APPROVER), null);
        assertThatThrownBy(() -> closing.close(FEBRUARY, null, "key", approver)).satisfies(is(ErrorCode.FORBIDDEN));
        var first = closing.close(FEBRUARY, null, "key", KIM);
        assertThat(closing.close(FEBRUARY, null, "key", KIM)).isEqualTo(first);
    }

    @Test
    @TlaInvariant("R08.R08_04_ClosedPeriodFrozen")
    void R08_04_진행_중인_거래가_있으면_끝날_때까지_마감이_기다린다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        var posted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var posting = CompletableFuture.supplyAsync(() -> scenario.run(customer, FEB_27, context -> {
            var row = ledger.post(context, id, NewMovement.writeOff(Money.won(1_000)));
            posted.countDown();
            await(release);
            return row;
        }), pool);
        await(posted);

        var closer = CompletableFuture.supplyAsync(() -> close(FEBRUARY), pool);
        awaitLockWait();
        assertThat(closer).isNotDone();
        release.countDown();

        assertThat(posting.get(10, TimeUnit.SECONDS).postingDate()).isEqualTo(FEB_27);
        closer.get(10, TimeUnit.SECONDS);
        assertThat(rowsPostedInFebruary()).hasSize(1);
    }

    @Test
    @TlaInvariant("R08.R08_04_ClosedPeriodFrozen")
    void R08_04_마감이_먼저_시작됐으면_거래가_기다렸다가_다음_열린_날짜에_들어간다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        try (var other = TestPostgres.connectAsApp(); var statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute("SELECT 1 FROM posting_gate WHERE id = 1 FOR UPDATE");
            statement.execute("UPDATE posting_gate SET closed_through = '2026-02-28' WHERE id = 1");
            var posting = CompletableFuture.supplyAsync(() -> scenario.allocate(customer, id, 1_000, FEB_27), pool);
            awaitLockWait();
            assertThat(posting).isNotDone();
            other.commit();
            assertThat(posting.get(10, TimeUnit.SECONDS).postingDate()).isEqualTo(MAR_1);
        }
        assertThat(rowsPostedInFebruary()).isEmpty();
    }

    @Test
    @TlaInvariant("R08.R08_04_ClosedPeriodFrozen")
    void R08_04_여러_고객의_거래가_몰리는_중에_마감해도_마감된_날짜에_기록이_늘지_않는다() throws Exception {
        var customers = new ArrayList<CustomerId>();
        var receivables = new ArrayList<ReceivableId>();
        for (int i = 0; i < 6; i++) {
            customers.add(CustomerId.newId());
            receivables.add(scenario.opened(customers.get(i), 100_000));
        }
        var closed = new AtomicBoolean();
        var started = new CountDownLatch(6);
        var workers = new ArrayList<CompletableFuture<Integer>>();
        for (int i = 0; i < 6; i++) {
            int n = i;
            workers.add(CompletableFuture.supplyAsync(() -> {
                int afterClose = 0;
                for (int count = 0; afterClose < 5 && count < 2_000; count++) {
                    boolean wasClosed = closed.get();
                    scenario.allocate(customers.get(n), receivables.get(n), 1, FEB_27);
                    if (count == 3) {
                        started.countDown();
                    }
                    afterClose += wasClosed ? 1 : 0;
                }
                return afterClose;
            }, pool));
        }
        await(started);
        close(FEBRUARY);
        var frozen = rowsPostedInFebruary();
        closed.set(true);

        for (var worker : workers) {
            assertThat(worker.get(60, TimeUnit.SECONDS)).isEqualTo(5);
        }
        assertThat(frozen).hasSizeGreaterThanOrEqualTo(24);
        assertThat(rowsPostedInFebruary()).isEqualTo(frozen);
        assertThat(jdbc.sql("SELECT count(*) FROM receivable_movements WHERE posting_date = '2026-03-01'").query(Long.class).single())
                .isGreaterThanOrEqualTo(30);
    }

    @Test
    void 두_사람이_동시에_마감해도_한_번만_마감된다() throws Exception {
        var closers = List.of("a", "b").stream().map(key -> CompletableFuture.supplyAsync(() -> {
            try {
                closing.close(FEBRUARY, null, key, KIM);
                return true;
            } catch (BusinessException e) {
                assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE);
                return false;
            }
        }, pool)).toList();
        var results = new ArrayList<Boolean>();
        for (var closer : closers) {
            results.add(closer.get(30, TimeUnit.SECONDS));
        }
        assertThat(results).containsExactlyInAnyOrder(true, false);
        assertThat(closing.closedPeriods()).hasSize(1);
    }

    private ClosedPeriod close(YearMonth month) {
        return closing.close(month, "월 마감", UUID.randomUUID().toString(), KIM);
    }

    private List<String> rowsPostedInFebruary() {
        return jdbc.sql("SELECT m::text FROM receivable_movements m WHERE posting_date <= '2026-02-28' ORDER BY id")
                .query(String.class).list();
    }

    /** 다른 연결이 락을 기다리기 시작할 때까지 기다린다. */
    private static void awaitLockWait() throws SQLException, InterruptedException {
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            for (int i = 0; i < 100; i++) {
                try (var waiting = statement.executeQuery(
                        "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%posting_gate%'")) {
                    waiting.next();
                    if (waiting.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(20);
            }
        }
        throw new AssertionError("락을 기다리는 연결이 없다");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
