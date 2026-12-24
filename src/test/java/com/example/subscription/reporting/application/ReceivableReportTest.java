package com.example.subscription.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Predicate;

import com.example.subscription.collections.application.port.NewReceipt.Method;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.reporting.application.ReceivableReport.Page;
import com.example.subscription.reporting.application.ReceivableReport.ReceiptTotals;
import com.example.subscription.reporting.application.ReceivableReport.Row;
import com.example.subscription.reporting.application.ReceivableReport.Summary;
import com.example.subscription.reporting.application.ReceivableReport.Totals;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.junit.jupiter.api.Test;

class ReceivableReportTest extends ReportingFixture {

    private static final LocalDate SECOND = LocalDate.of(2026, 4, 2);

    private final CustomerId other = CustomerId.newId();

    /** 모든 상태의 채권이 하나 이상 있다. 두 구독은 회차가 둘이고, 오늘은 두 번째 회차의 기한 안이다. */
    private void everyState() {
        SubscriptionId first = started(customer, 10_000, null);
        SubscriptionId second = started(other, 7_000, null);
        issueOn(START);
        ReceivableId writtenOff = issued(CustomerId.newId(), 4_000);
        posted(receivables.get(writtenOff).customerId(), writtenOff, MovementKind.WRITE_OFF, 4_000);
        ReceivableId adjusted = issued(CustomerId.newId(), 3_000);
        posted(receivables.get(adjusted).customerId(), adjusted, MovementKind.CREDIT, 3_000);
        ReceivableId zero = issued(CustomerId.newId(), 0);
        for (ReceivableId id : List.of(writtenOff, adjusted, zero)) {
            subscriptions.suspend(receivables.get(id).subscriptionId(), "정지", key(), OPERATOR);
        }
        paid(customer, receivable(first, 1), Method.CARD, 10_000);
        paid(other, receivable(second, 1), Method.BANK_TRANSFER, 2_000);
        // 취소한 충당의 수단으로는 찾지 않는다.
        reversed(other, paid(other, receivable(second, 1), Method.CARD, 1_000), 1_000);
        paymentMethod(customer, "****-1234");
        issueOn(SECOND);
        done(other, context -> {
            ledger.setDisputed(context, receivable(second, 1), true);
            return null;
        });
    }

    @Test
    void R10_01_조건마다_맞는_채권이_모두_있고_맞지_않는_채권은_없다() {
        everyState();
        List<Row> all = list(filter(null)).items();
        assertThat(all).hasSize(7);
        assertThat(all).extracting(Row::state).contains(CollectionState.values());
        SubscriptionId subscription = new SubscriptionId(all.getFirst().subscriptionId());

        var cases = new LinkedHashMap<ReceivableFilter, Predicate<Row>>();
        cases.put(filter(customer), row -> row.customerId().equals(customer.value()));
        cases.put(with(subscription, null, null, null, null), row -> row.subscriptionId().equals(subscription.value()));
        for (var status : SubscriptionStatus.values()) {
            cases.put(with(null, status, null, null, null), row -> status == jdbc.sql("SELECT status FROM subscriptions WHERE id = ?")
                    .param(row.subscriptionId()).query(SubscriptionStatus.class).single());
        }
        for (var state : CollectionState.values()) {
            cases.put(with(null, null, state, null, null), row -> row.state() == state);
        }
        for (boolean value : new boolean[] {true, false}) {
            cases.put(with(null, null, null, value, null), row -> row.overdue() == value);
            cases.put(new ReceivableFilter(null, null, null, null, null, null, null, null, null, null, null, value, null),
                    row -> row.customerId().equals(customer.value()) == value);
            cases.put(new ReceivableFilter(null, null, null, null, null, null, null, null, null, null, null, null, value),
                    row -> row.disputed() == value);
        }
        cases.put(with(null, null, null, null, Method.CARD), row -> row.customerId().equals(customer.value()) && row.cycleNumber() == 1);
        cases.put(with(null, null, null, null, Method.BANK_TRANSFER), row -> row.customerId().equals(other.value()) && row.cycleNumber() == 1);
        cases.put(with(null, null, null, null, Method.OTHER), row -> false);
        cases.put(new ReceivableFilter(null, null, null, 2, null, null, null, null, null, null, null, null, null),
                row -> row.cycleNumber() == 2);
        cases.put(new ReceivableFilter(null, null, null, null, SECOND, SECOND, null, null, null, null, null, null, null),
                row -> row.serviceStart().equals(SECOND));
        cases.put(new ReceivableFilter(null, null, null, null, null, null, DUE.plusDays(1), SECOND.plusDays(7), null, null, null, null, null),
                row -> row.dueDate().isAfter(DUE));
        cases.put(new ReceivableFilter(null, null, null, null, null, null, null, DUE, null, null, null, null, null),
                row -> !row.dueDate().isAfter(DUE));
        // 조건이 여럿이면 모두 만족해야 한다.
        cases.put(new ReceivableFilter(other, null, null, 1, null, null, null, null, CollectionState.PARTIALLY_PAID, true, null, null, null),
                row -> row.customerId().equals(other.value()) && row.cycleNumber() == 1);

        cases.forEach((filter, expected) -> {
            Page page = list(filter);
            assertThat(page.items()).as(filter.toString()).isEqualTo(all.stream().filter(expected).toList());
            assertThat(page.totals()).as(filter.toString()).isEqualTo(sum(page.items()));
        });
    }

    @Test
    void R10_01_목록의_상태와_연체는_채권의_판단과_같다() {
        everyState();
        LocalDate today = BusinessTime.dateOf(clock.instant());
        for (Page page : List.of(list(filter(null)), past(filter(null), today, clock.instant()))) {
            assertThat(page.items()).hasSize(7).allSatisfy(row -> {
                Receivable receivable = receivables.get(new ReceivableId(row.receivableId()));
                assertThat(row.state()).isEqualTo(receivable.state());
                assertThat(row.overdue()).isEqualTo(receivable.overdueOn(today));
                assertThat(row.outstanding()).isEqualTo(receivable.balance().amount());
                assertThat(row.principal()).isEqualTo(receivable.principal().amount()).isEqualTo(row.original() + row.adjusted());
                assertThat(row.dueDate()).isEqualTo(receivable.dueDate());
            });
        }
    }

    @Test
    void R10_01_쪽을_넘겨도_빠지거나_겹치지_않고_합계는_조건_전체의_합이다() {
        everyState();
        Page all = list(filter(null));
        for (Instant knownAt : new Instant[] {null, clock.instant()}) {
            var collected = new ArrayList<Row>();
            String cursor = null;
            do {
                Page page = reports.list(filter(null), null, knownAt, cursor, 2, KIM);
                assertThat(page.items()).hasSizeBetween(1, 2);
                assertThat(page.totals()).isEqualTo(all.totals());
                collected.addAll(page.items());
                cursor = page.nextCursor();
            } while (cursor != null);
            assertThat(collected).extracting(Row::receivableId)
                    .containsExactlyElementsOf(all.items().stream().map(Row::receivableId).toList());
        }
        // 마지막 쪽이 가득 차도 빈 쪽을 더 알리지 않는다.
        assertThat(reports.list(filter(null), null, null, null, 7, KIM).nextCursor()).isNull();
    }

    @Test
    void R10_02_회수액과_상각액과_미충당_수납금을_섞지_않는다() {
        ReceivableId receivable = issued(customer, 10_000);
        ReceiptId receipt = received(customer, Method.BANK_TRANSFER, 6_000);
        allocated(customer, receipt, receivable, 3_000);
        posted(customer, receivable, MovementKind.WRITE_OFF, 2_000);
        received(null, Method.BANK_TRANSFER, 500);
        var refund = refundRequested(customer, receipt, 1_000);
        clock.moveTo(DUE.plusDays(1));

        var receivables = new Totals(1, 10_000, 0, 10_000, 3_000, 2_000, 5_000, 5_000);
        for (Summary summary : List.of(now(null), past(null))) {
            assertThat(summary.receivables()).isEqualTo(receivables);
            assertThat(summary.receipts()).isEqualTo(new ReceiptTotals(6_500, 0, 3_000, 3_500, 1_000, 500));
        }
        // 환불이 확인되면 묶인 금액과 미충당이 함께 준다. 채권은 그대로다.
        refunded(customer, receipt, refund, 1_000);
        for (Summary summary : List.of(now(customer), past(customer))) {
            assertThat(summary.receivables()).isEqualTo(receivables);
            assertThat(summary.receipts()).isEqualTo(new ReceiptTotals(6_000, 1_000, 3_000, 2_000, 0, 0));
        }
    }

    /** 처리할 때마다 답을 받아 두고, 모든 처리가 끝난 뒤 같은 조건으로 다시 묻는다. */
    @Test
    @TlaInvariant("R08.R08_03_PastAnswerStable")
    void R08_03_한_번_답한_과거의_목록과_합계는_그_뒤의_거래로_바뀌지_않는다() {
        var answers = new ArrayList<Object>();
        Runnable ask = () -> {
            LocalDate today = BusinessTime.dateOf(clock.instant());
            for (CustomerId owner : new CustomerId[] {null, customer}) {
                answers.add(reports.summary(owner, today, clock.instant(), KIM));
                answers.add(past(filter(owner), today, clock.instant()));
            }
            tick();
        };
        SubscriptionId id = started(customer, 10_000, null);
        issueOn(START);
        ask.run();
        ReceiptId unknown = received(null, Method.BANK_TRANSFER, 12_000);
        ask.run();
        clock.moveTo(DUE.plusDays(1));
        ask.run();
        done(customer, context -> {
            receipts.identify(context, unknown, customer);
            return null;
        });
        ask.run();
        allocated(customer, unknown, receivable(id, 1), 10_000);
        ask.run();
        // 완납한 뒤 추가 청구해 납부기한이 늦춰진다(Q33).
        clock.moveTo(LocalDate.of(2026, 3, 20));
        done(customer, context -> {
            ledger.extendDueDate(context, receivable(id, 1), LocalDate.of(2026, 3, 27));
            return null;
        });
        posted(customer, receivable(id, 1), MovementKind.ADD_CHARGE, 1_000);
        ask.run();
        refunded(customer, unknown, refundRequested(customer, unknown, 2_000), 2_000);
        issueOn(SECOND);
        posted(customer, receivable(id, 2), MovementKind.WRITE_OFF, 10_000);
        issued(other, 5_000);
        ask.run();

        for (Object answer : answers) {
            Object again = switch (answer) {
                case Summary summary -> reports.summary(summary.customerId() == null ? null : customer,
                        summary.basis().asOfDate(), summary.basis().knownAt(), KIM);
                case Page page -> past(filter(answers.indexOf(page) % 4 == 3 ? customer : null), page.basis().asOfDate(),
                        page.basis().knownAt());
                default -> throw new IllegalStateException();
            };
            assertThat(again).isEqualTo(answer);
        }
        // 기한 다음 날에는 연체였고, 그때는 누구의 돈인지 몰랐다.
        assertThat(((Summary) answers.get(8)).receivables().overdue()).isEqualTo(10_000);
        assertThat(((Summary) answers.get(8)).receipts().unidentified()).isEqualTo(12_000);
        assertThat(((Summary) answers.get(10)).receipts().unallocated()).isZero();
        assertThat(((Summary) answers.get(14)).receipts().unallocated()).isEqualTo(12_000);
        assertThat(((Page) answers.get(21)).items().getFirst().dueDate()).isEqualTo(LocalDate.of(2026, 3, 27));
    }

    /** 지금 아는 그날과 그날 알던 것은 다르다(Q24). */
    @Test
    void 늦게_저장한_거래는_지금_아는_과거에만_들어간다() {
        ReceivableId receivable = issued(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 5));
        scenario.allocate(customer, receivable, 4_000, LocalDate.of(2026, 3, 3));
        tick();
        LocalDate third = LocalDate.of(2026, 3, 3);
        Instant endOfThird = Instant.parse("2026-03-03T14:59:59.999999999Z");
        assertThat(reports.summary(null, third, null, KIM).receivables().outstanding()).isEqualTo(6_000);
        Summary known = reports.summary(null, null, endOfThird, KIM);
        assertThat(known.receivables().outstanding()).isEqualTo(10_000);
        assertThat(known.basis()).isEqualTo(new ReportBasis(third, Instant.parse("2026-03-03T14:59:59.999999Z")));
        // 확정하기 전날에는 채권이 없다.
        assertThat(reports.summary(null, START.minusDays(1), null, KIM).receivables().count()).isZero();
    }

    @Test
    void 답이_나중에_바뀔_조건은_거부한다() {
        LocalDate today = BusinessTime.dateOf(clock.instant());
        assertThatThrownBy(() -> reports.summary(null, today.plusDays(1), null, KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> reports.summary(null, null, clock.instant().plusSeconds(1), KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        for (ReceivableFilter filter : List.of(with(null, SubscriptionStatus.ACTIVE, null, null, null),
                new ReceivableFilter(null, null, null, null, null, null, null, null, null, null, null, true, null),
                new ReceivableFilter(null, null, null, null, null, null, null, null, null, null, null, null, true))) {
            assertThatThrownBy(() -> past(filter, today, clock.instant())).satisfies(is(ErrorCode.INVALID_REQUEST));
        }
    }

    /** 현재로 답한 것은 저장 시각의 기준이 없다고 알린다. */
    @Test
    void 현재_목록에는_저장_시각이_없다() {
        assertThat(list(filter(null)).basis()).isEqualTo(new ReportBasis(START, null));
    }

    private Page list(ReceivableFilter filter) {
        return reports.list(filter, null, null, null, 200, KIM);
    }

    private Page past(ReceivableFilter filter, LocalDate asOf, Instant knownAt) {
        return reports.list(filter, asOf, knownAt, null, 200, KIM);
    }

    private Summary now(CustomerId owner) {
        return reports.summary(owner, null, null, KIM);
    }

    private Summary past(CustomerId owner) {
        return reports.summary(owner, BusinessTime.dateOf(clock.instant()), clock.instant(), KIM);
    }

    private static ReceivableFilter with(SubscriptionId subscription, SubscriptionStatus status, CollectionState state,
            Boolean overdue, Method paidBy) {
        return new ReceivableFilter(null, subscription, status, null, null, null, null, null, state, overdue, paidBy, null, null);
    }

    private static Totals sum(List<Row> rows) {
        return new Totals(rows.size(), rows.stream().mapToLong(Row::original).sum(), rows.stream().mapToLong(Row::adjusted).sum(),
                rows.stream().mapToLong(Row::principal).sum(), rows.stream().mapToLong(Row::collected).sum(),
                rows.stream().mapToLong(Row::writtenOff).sum(), rows.stream().mapToLong(Row::outstanding).sum(),
                rows.stream().filter(Row::overdue).mapToLong(Row::outstanding).sum());
    }
}
