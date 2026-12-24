package com.example.subscription.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.example.subscription.collections.application.port.NewReceipt.Method;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.reporting.application.ReceivableReport.Page;
import com.example.subscription.reporting.application.ReceivableReport.Row;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

/** 거래와 조회가 서로 다른 연결을 쓰는 실제 PostgreSQL에서 겹친다. */
class ReportConcurrencyTest extends ReportingFixture {

    @MockitoSpyBean
    ReceivableReportStore store;

    /** 저장 시각은 정해졌지만 아직 저장되지 않은 충당이 있을 때 그 시각을 넘긴 과거를 묻는다. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @TlaInvariant("R08.R08_03_PastAnswerStable")
    void R08_03_진행_중인_거래가_끝난_뒤에_답해_과거_합계가_바뀌지_않는다(boolean allCustomers) throws Exception {
        ReceivableId receivable = issued(customer, 10_000);
        ReceiptId receipt = received(customer, Method.BANK_TRANSFER, 4_000);
        CustomerId scope = allCustomers ? null : customer;
        var running = start(receipt, receivable);
        clock.advance(Duration.ofMinutes(1));
        Instant knownAt = clock.instant();
        LocalDate asOf = START;

        var summary = CompletableFuture.supplyAsync(() -> reports.summary(scope, asOf, knownAt, KIM));
        awaitBlocked(1);
        var list = CompletableFuture.supplyAsync(() -> reports.list(filter(scope), asOf, knownAt, null, 50, KIM));
        awaitBlocked(2);
        assertThat(summary).isNotDone();
        assertThat(list).isNotDone();
        running.finish();

        var answered = summary.get(10, TimeUnit.SECONDS);
        assertThat(answered.receivables().outstanding()).isEqualTo(6_000);
        assertThat(answered.receipts().unallocated()).isZero();
        assertThat(list.get(10, TimeUnit.SECONDS).totals().collected()).isEqualTo(4_000);
        tick();
        paid(customer, receivable, Method.CARD, 1_000);
        assertThat(reports.summary(scope, asOf, knownAt, KIM)).isEqualTo(answered);
        assertThat(reports.list(filter(scope), asOf, knownAt, null, 50, KIM)).isEqualTo(list.get());
    }

    @Test
    void 기다리다_실패하면_틀린_값을_답하지_않는다() throws Exception {
        ReceivableId receivable = issued(customer, 10_000);
        var running = start(received(customer, Method.CARD, 4_000), receivable);
        clock.advance(Duration.ofMinutes(1));
        try {
            for (CustomerId scope : new CustomerId[] {null, customer}) {
                assertThatThrownBy(() -> reports.summary(scope, null, clock.instant(), KIM))
                        .isInstanceOfSatisfying(ResponseStatusException.class,
                                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
            }
        } finally {
            running.finish();
        }
    }

    @Test
    void 현재_목록과_고객_요약은_진행_중인_거래를_기다리지_않는다() throws Exception {
        ReceivableId receivable = issued(customer, 10_000);
        var running = start(received(customer, Method.CARD, 4_000), receivable);
        try {
            assertThat(within(() -> reports.list(filter(null), null, null, null, 50, KIM)).totals().outstanding()).isEqualTo(10_000);
            assertThat(within(() -> reports.summary(null, null, null, KIM)).receipts().unallocated()).isEqualTo(4_000);
            assertThat(within(() -> summaries.own(self)).totals().outstanding()).isEqualTo(10_000);
        } finally {
            running.finish();
        }
    }

    /** 목록을 읽고 합계를 읽기 전에 다른 연결에서 충당이 저장된다. */
    @Test
    void 한_응답의_목록과_합계는_같은_시점의_자료다() {
        ReceivableId receivable = issued(customer, 10_000);
        doAnswer(call -> {
            within(() -> paid(customer, receivable, Method.CARD, 4_000));
            return call.callRealMethod();
        }).when(store).totals(any(), any());
        Page page = reports.list(filter(null), null, null, null, 50, KIM);
        assertThat(page.items()).extracting(Row::outstanding).containsExactly(10_000L);
        assertThat(page.totals().outstanding()).isEqualTo(10_000);
        assertThat(receivables.get(receivable).balance().amount()).isEqualTo(6_000);
    }

    private record Running(CountDownLatch gate, CompletableFuture<?> work) {

        void finish() throws Exception {
            gate.countDown();
            work.get(10, TimeUnit.SECONDS);
        }
    }

    /** 충당을 기록했지만 아직 커밋하지 않은 거래. */
    private Running start(ReceiptId receipt, ReceivableId receivable) throws InterruptedException {
        var gate = new CountDownLatch(1);
        var recorded = new CountDownLatch(1);
        var work = CompletableFuture.runAsync(() -> scenario.run(customer, null, context -> {
            settlement.allocate(context, receipt, receivable, Money.won(4_000), "입금 대조");
            recorded.countDown();
            try {
                if (!gate.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("끝내라는 신호가 없다");
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return null;
        }));
        assertThat(recorded.await(10, TimeUnit.SECONDS)).isTrue();
        return new Running(gate, work);
    }

    private static <T> T within(Supplier<T> work) {
        return CompletableFuture.supplyAsync(work).orTimeout(3, TimeUnit.SECONDS).join();
    }

    private static void awaitBlocked(int count) throws Exception {
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            for (int i = 0; i < 200; i++) {
                try (var rows = statement.executeQuery("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'""")) {
                    rows.next();
                    if (rows.getInt(1) >= count) {
                        return;
                    }
                }
                Thread.sleep(25);
            }
        }
        throw new AssertionError("조회가 거래를 기다리지 않는다");
    }
}
