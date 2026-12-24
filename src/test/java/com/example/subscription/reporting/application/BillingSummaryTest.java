package com.example.subscription.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.billing.application.CycleService;
import com.example.subscription.collections.application.port.NewReceipt.Method;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.reporting.application.BillingSummary.AllocationState;
import com.example.subscription.reporting.application.BillingSummary.AllocationStatus;
import com.example.subscription.reporting.application.BillingSummary.BillingStatus;
import com.example.subscription.reporting.application.BillingSummary.Cycle;
import com.example.subscription.reporting.application.BillingSummary.ReceiptStatus;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class BillingSummaryTest extends ReportingFixture {

    private static final Actor SUPPORT = new Actor("choi", Set.of(Role.SUPPORT_READONLY), null);
    private static final LocalDate SECOND = LocalDate.of(2026, 4, 2);

    @Autowired
    CycleService cycles;

    @Test
    void R06_02_모든_회차의_예정액과_확정액과_회수액과_미수잔액이_원장에서_계산한_값과_같다() {
        SubscriptionId first = started(customer, 10_000, data.policy("DISCOUNT", "{\"percent\": 10, \"fixedAmount\": {\"amount\": 0}, \"cycles\": 2}"));
        SubscriptionId second = started(customer, 7_000, null);
        issueOn(START);
        paid(customer, receivable(first, 1), Method.CARD, 6_000);
        posted(customer, receivable(first, 1), MovementKind.CREDIT, 1_000);
        posted(customer, receivable(first, 1), MovementKind.ADD_CHARGE, 500);
        reversed(customer, paid(customer, receivable(second, 1), Method.BANK_TRANSFER, 7_000), 3_000);
        issueOn(SECOND);
        posted(customer, receivable(second, 2), MovementKind.WRITE_OFF, 2_000);
        // 다른 고객의 자료는 섞이지 않는다.
        issued(CustomerId.newId(), 99_000);

        BillingSummary summary = summaries.own(self);

        assertThat(summary.subscriptions()).extracting(s -> s.cycles().size()).containsExactly(3, 3);
        for (var subscription : summary.subscriptions()) {
            for (Cycle cycle : subscription.cycles().subList(0, 2)) {
                assertThat(cycle.expected()).isNull();
                UUID id = cycle.receivable().receivableId();
                assertThat(cycle.receivable().confirmed()).isEqualTo(ledger(id, "NOT IN ('ALLOCATE', 'UNALLOCATE', 'WRITE_OFF')"));
                assertThat(cycle.receivable().collected()).isEqualTo(-ledger(id, "IN ('ALLOCATE', 'UNALLOCATE')"));
                assertThat(cycle.receivable().outstanding()).isEqualTo(ledger(id, "IS NOT NULL"));
            }
            Cycle upcoming = subscription.cycles().getLast();
            var planned = cycles.overview(new SubscriptionId(subscription.subscriptionId()), self).upcoming();
            assertThat(upcoming.receivable()).isNull();
            assertThat(upcoming.expected()).isEqualTo(planned.expected().total().amount());
            assertThat(upcoming.serviceStart()).isEqualTo(planned.plan().period().start()).isEqualTo(LocalDate.of(2026, 5, 2));
        }
        // 9,000 + 500 - 1,000 - 6,000 = 2,500이고 할인은 두 회차까지다.
        assertThat(cycle(summary, 0, 1).receivable()).extracting(r -> r.confirmed(), r -> r.collected(), r -> r.outstanding())
                .containsExactly(8_500L, 6_000L, 2_500L);
        assertThat(cycle(summary, 0, 3).expected()).isEqualTo(10_000);
        assertThat(summary.totals()).isEqualTo(new BillingSummary.Totals(31_500, 10_000, null, 19_500, 5_500, 3_000));
    }

    @Test
    void R06_01_구독과_청구와_채권과_결제와_수납과_충당의_상태를_따로_보인다() {
        ReceivableId receivable = issued(customer, 10_000);
        UUID method = paymentMethod(customer, "신한 ****-1234");
        collection(receivable, "VERIFYING", null);
        jdbc.sql("""
                INSERT INTO payment_attempts (id, receivable_id, customer_id, attempt_no, amount, provider, payment_method_id,
                                              provider_request_key, status, prepared_at, dispatched_at)
                VALUES (?, ?, ?, 1, 10000, 'fake', ?, 'request-key', 'UNKNOWN', now(), now())""")
                .params(UUID.randomUUID(), receivable.value(), customer.value(), method).update();
        var receipt = received(customer, Method.BANK_TRANSFER, 5_000);
        var allocation = allocated(customer, receipt, receivable, 3_000);
        SubscriptionId id = receivables.get(receivable).subscriptionId();
        clock.moveTo(DUE.plusDays(1));
        subscriptions.suspend(id, "확인", key(), OPERATOR);

        BillingSummary summary = summaries.own(self);
        Cycle cycle = cycle(summary, 0, 1);
        assertThat(summary.subscriptions().getFirst().status()).isEqualTo(SubscriptionStatus.SUSPENDED);
        assertThat(cycle.billingStatus()).isEqualTo(BillingStatus.FINALIZED);
        assertThat(cycle.receivable().state()).isEqualTo("PARTIALLY_PAID");
        assertThat(cycle.receivable().overdue()).isTrue();
        assertThat(cycle.payment().collectionStatus()).isEqualTo("VERIFYING");
        assertThat(cycle.payment().lastAttempt().status()).isEqualTo("UNKNOWN");
        assertThat(summary.receipts()).extracting(r -> r.status(), r -> r.allocationState())
                .containsExactly(tuple(ReceiptStatus.CONFIRMED, AllocationState.PARTIALLY_ALLOCATED));
        assertThat(summary.receipts().getFirst().allocations()).extracting(a -> a.status(), a -> a.effective())
                .containsExactly(tuple(AllocationStatus.ACTIVE, 3_000L));
        assertThat(summary.paymentMethod()).isEqualTo("신한 ****-1234");
        // 이용 중이 아니면 다음 회차의 예정이 없다.
        assertThat(summary.subscriptions().getFirst().cycles()).hasSize(1);

        // 충당과 수납의 상태만 바뀌고 나머지는 그대로다.
        reversed(customer, allocation, 3_000);
        refunded(customer, receipt, refundRequested(customer, receipt, 2_000), 2_000);
        BillingSummary after = summaries.own(self);
        assertThat(after.receipts()).extracting(r -> r.status(), r -> r.allocationState(), r -> r.unallocated())
                .containsExactly(tuple(ReceiptStatus.PARTIALLY_RETURNED, AllocationState.REVERSED, 3_000L));
        assertThat(after.receipts().getFirst().allocations().getFirst().status()).isEqualTo(AllocationStatus.REVERSED);
        assertThat(cycle(after, 0, 1).receivable().state()).isEqualTo("OPEN");
        assertThat(cycle(after, 0, 1).payment()).isEqualTo(cycle.payment());
        assertThat(after.subscriptions().getFirst().status()).isEqualTo(SubscriptionStatus.SUSPENDED);
    }

    @Test
    void R06_01_0원_회차는_완납이_아니라_청구액_없음이다() {
        issued(customer, 0);
        Cycle cycle = cycle(summaries.own(self), 0, 1);
        assertThat(cycle.receivable().state()).isEqualTo("ZERO_CHARGE");
        assertThat(cycle.receivable().confirmed()).isZero();
        assertThat(cycle.receivable().overdue()).isFalse();
    }

    @Test
    void R06_01_청구가_취소된_회차는_취소로_보인다() {
        ReceivableId receivable = issued(customer, 10_000);
        done(customer, context -> {
            var original = billing.invoicesOf(receivables.get(receivable).cycleId()).getFirst();
            UUID note = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO invoices VALUES (?, ?, ?, 'VOID_NOTE', -10000, NULL, ?, ?, NULL, NULL, '취소', ?, '2026-03-02', now())""")
                    .params(note, original.cycleId().value(), note.toString(), original.id().value(), original.id().value(),
                            context.id().value()).update();
            jdbc.sql("INSERT INTO invoice_lines VALUES (?, 1, 'ADJUSTMENT', -10000, NULL, NULL, '취소')").param(note).update();
            return ledger.post(context, receivable, NewMovement
                    .ofInvoice(MovementKind.VOID, Money.won(10_000),
                            new InvoiceId(note)));
        });
        Cycle cycle = cycle(summaries.own(self), 0, 1);
        assertThat(cycle.billingStatus()).isEqualTo(BillingStatus.VOIDED);
        assertThat(cycle.receivable().state()).isEqualTo("CLOSED_ADJUSTED");
    }

    /** 상각은 고객에게 알리지 않는다(Q40). 받은 돈이 아니므로 완납이나 회수액으로도 보이지 않는다. */
    @Test
    void 상각은_운영자에게만_보이고_고객에게_완납으로_보이지_않는다() {
        ReceivableId receivable = issued(customer, 10_000);
        paid(customer, receivable, Method.CARD, 4_000);
        posted(customer, receivable, MovementKind.WRITE_OFF, 6_000);

        BillingSummary own = summaries.own(self);
        assertThat(cycle(own, 0, 1).receivable().state()).isEqualTo("CLOSED");
        assertThat(cycle(own, 0, 1).receivable().writtenOff()).isNull();
        assertThat(cycle(own, 0, 1).receivable().collected()).isEqualTo(4_000);
        BillingSummary shown = summaries.of(customer, SUPPORT);
        assertThat(cycle(shown, 0, 1).receivable().state()).isEqualTo(CollectionState.CLOSED_WRITTEN_OFF.name());
        assertThat(shown.totals()).isEqualTo(new BillingSummary.Totals(10_000, 4_000, 6_000L, 0, 0, 0));
    }

    @Test
    void 다음_자동결제일은_처음_날짜가_아니라_회수_일정에서_읽고_낼_돈이_없으면_비운다() {
        ReceivableId receivable = issued(customer, 10_000);
        LocalDate again = LocalDate.of(2026, 3, 20);
        collection(receivable, "SCHEDULED", again);
        assertThat(cycle(summaries.own(self), 0, 1).payment().nextAttemptOn()).isEqualTo(again);
        paid(customer, receivable, Method.BANK_TRANSFER, 10_000);
        assertThat(cycle(summaries.own(self), 0, 1).payment().nextAttemptOn()).isNull();
        assertThat(cycle(summaries.own(self), 0, 2).payment().nextAttemptOn()).isEqualTo(SECOND);
    }

    @Test
    void 자료가_없는_고객은_빈_요약이다() {
        BillingSummary summary = summaries.own(self);
        assertThat(summary.subscriptions()).isEmpty();
        assertThat(summary.receipts()).isEqualTo(List.of());
        assertThat(summary.totals()).isEqualTo(new BillingSummary.Totals(0, 0, null, 0, 0, 0));
    }

    private static Cycle cycle(BillingSummary summary, int subscription, int number) {
        return summary.subscriptions().get(subscription).cycles().get(number - 1);
    }

    private long ledger(UUID receivable, String kinds) {
        return jdbc.sql("SELECT coalesce(sum(amount), 0)::bigint FROM receivable_movements WHERE receivable_id = ? AND kind " + kinds)
                .param(receivable).query(Long.class).single();
    }
}
