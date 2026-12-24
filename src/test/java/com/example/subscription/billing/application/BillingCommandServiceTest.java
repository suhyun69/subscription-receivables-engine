package com.example.subscription.billing.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.IntStream;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingCommands.PlanChangeKind;
import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.PlanVersion;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.subscription.application.port.SubscriptionTerm;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class BillingCommandServiceTest {

    private static final LocalDate START = LocalDate.of(2026, 3, 2);
    private static final BillingPolicy POLICY = new BillingPolicy(7);

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    BillingCommands commands;
    @Autowired
    BillingQueries queries;
    @Autowired
    CycleCalculator calculator;
    @Autowired
    Operations operations;
    @Autowired
    TestData data;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;

    SubscriptionId subscription;

    @BeforeEach
    void setUp() {
        subscription = data.subscription(customer, START);
    }

    @Test
    @TlaInvariant({"R03.R03_01_OneCyclePerPeriod", "R03.R03_01_NumberStable"})
    void R03_01_날짜를_다시_계산해도_같은_번호의_같은_회차다() {
        BillingCycle first = planned(plan(1, START, 2));
        BillingCycle again = planned(plan(1, START, 15));

        assertThat(again.id()).isEqualTo(first.id());
        assertThat(again.plan().cycleNumber()).isEqualTo(1);
        assertThat(again.plan().stub()).isTrue();
        assertThat(queries.cyclesOf(subscription)).containsExactly(again);
    }

    @Test
    @TlaInvariant("R03.R03_01_OneCyclePerPeriod")
    void R03_01_청구일을_옮긴_뒤에도_같은_이용기간의_회차를_새로_만들_수_없다() {
        // 명세의 잘못된 설계 keybydate: 청구일로 회차를 찾으면 날짜를 옮긴 뒤 같은 기간이 또 생긴다.
        BillingCycle cycle = planned(plan(1, START, 2));
        jdbc.sql("UPDATE billing_cycles SET billing_date = billing_date + 5, collection_date = collection_date + 5 WHERE id = ?")
                .param(cycle.id().value()).update();

        assertThat(planned(plan(1, START, 2)).id()).isEqualTo(cycle.id());
        assertCode(ErrorCode.INVALID_STATE, () -> planned(plan(2, START, 2)));
        assertCode(ErrorCode.INVALID_STATE, () -> planned(plan(2, START.plusDays(10), 2)));
        assertThat(queries.cyclesOf(subscription)).hasSize(1);
    }

    @Test
    @TlaInvariant("R03.R03_01_OneCyclePerPeriod")
    void R03_01_동시에_만들어도_회차는_하나다() {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var futures = IntStream.range(0, 6).mapToObj(i -> CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return planned(plan(1, START, 2)).id();
            }, pool)).toList();
            start.countDown();
            assertThat(futures.stream().map(CompletableFuture::join).distinct()).hasSize(1);
        }
        assertThat(queries.cyclesOf(subscription)).hasSize(1);
    }

    @Test
    void 확정하면_원본과_항목과_근거가_남고_합이_맞는다() {
        CycleId cycle = planned(plan(1, START, 2)).id();
        Invoice invoice = finalize(cycle, term(null), null, new DiscountPolicy(0, Money.ZERO, null));

        assertThat(invoice.kind()).isEqualTo(Invoice.Kind.ORIGINAL);
        assertThat(invoice.amount()).isEqualTo(Money.won(10_000));
        assertThat(invoice.dueDate()).isEqualTo("2026-03-09");
        assertThat(invoice.rootId()).isEqualTo(invoice.id());
        assertThat(queries.effectiveInvoice(cycle)).contains(invoice);
        assertThat(queries.finalizedCycleOn(subscription, LocalDate.of(2026, 4, 1))).map(BillingCycle::id).contains(cycle);
        assertThat(queries.finalizedCycleOn(subscription, LocalDate.of(2026, 4, 2))).isEmpty();
        assertThat(jdbc.sql("SELECT output -> 'total' ->> 'amount' || '/' || algorithm_version FROM pricing_snapshots")
                .query(String.class).single()).isEqualTo("10000/1");
        assertThat(jdbc.sql("SELECT type FROM outbox_events").query(String.class).list()).containsExactly("INVOICE_ISSUED");
    }

    @Test
    void 다시_확정하거나_시작_전에_확정하거나_지난_납부기한으로_확정할_수_없다() {
        CycleId first = planned(plan(1, START, 2)).id();
        PricedCharge charge = price(plan(1, START, 2), null, 0);
        assertCode(ErrorCode.INVALID_REQUEST, () -> run(context ->
                commands.finalizeCycle(context, first, term(null), null, START.minusDays(1), charge)));
        finalize(first, term(null), null, null);
        assertCode(ErrorCode.INVALID_STATE, () -> finalize(first, term(null), null, null));
        assertCode(ErrorCode.INVALID_STATE, () -> planned(plan(1, START, 15)));
        CycleId second = planned(plan(2, LocalDate.of(2026, 4, 2), 2)).id();
        assertCode(ErrorCode.INVALID_STATE, () -> finalize(second, term(null), null, null));
    }

    @Test
    void 늦게_확정하면_지난_자동결제_예정일은_확정한_날이_된다() {
        CycleId cycle = planned(plan(1, START, 2)).id();
        clock.moveTo(START.plusDays(10));
        Invoice invoice = run(context -> commands.finalizeCycle(context, cycle, term(null), null, context.today().plusDays(7),
                price(plan(1, START, 2), null, 0)));
        assertThat(queries.cycle(cycle).plan().collectionDate()).isEqualTo(START.plusDays(10));
        assertThat(queries.cycle(cycle).plan().dueDate()).isEqualTo(START.plusDays(17)).isEqualTo(invoice.dueDate());
    }

    @Test
    void 할인_회차는_0원_회차도_세고_재발행은_세지_않는다() {
        PolicyVersionId policy = data.policy("DISCOUNT", "{}");
        PolicyVersionId other = data.policy("DISCOUNT", "{}");
        CycleId cycle = planned(plan(1, START, 2)).id();
        Invoice free = finalize(cycle, term(policy), 1, new DiscountPolicy(100, Money.ZERO, 3));
        assertThat(free.amount()).isEqualTo(Money.ZERO);
        assertThat(queries.countDiscountedCycles(subscription, policy)).isEqualTo(1);

        run(context -> commands.addVoidNote(context, free.id(), Money.ZERO, "오류"));
        run(context -> commands.addReplacement(context, free.id(), START.plusDays(7), price(plan(1, START, 2), null, 0), "정정"));

        assertThat(queries.countDiscountedCycles(subscription, policy)).isEqualTo(1);
        assertThat(queries.countDiscountedCycles(subscription, other)).isZero();
    }

    @Test
    @TlaInvariant({"R07.R07_01_InvoiceUnchanged", "R01.R01_07_InvoiceUnchanged"})
    void R07_01_R01_07_추가_청구와_차감과_취소를_해도_확정한_문서는_그대로다() {
        CycleId cycle = planned(plan(1, START, 2)).id();
        Invoice original = finalize(cycle, term(null), null, null);

        String basis = basis();

        // 새 요금제를 발행하고, 그 요금제로 올린 차액을 추가 청구한다.
        data.planVersion(Money.won(15_000));
        PricedCharge difference = calculator.upgradeDifference(planVersion(10_000), planVersion(15_000), null, 0,
                plan(1, START, 2), START.plusDays(15));
        Invoice debit = run(context -> commands.addDebitNote(context, cycle, START.plusDays(7), difference.lines(), "업그레이드"));
        Invoice credit = run(context -> commands.addCreditNote(context, cycle, Money.won(3_000), "장애 보상"));
        Money remaining = original.amount().plus(debit.amount()).plus(credit.amount());
        Invoice voided = run(context -> commands.addVoidNote(context, original.id(), remaining, "잘못된 청구"));

        assertThat(queries.invoicesOf(cycle)).containsExactly(original, debit, credit, voided);
        assertThat(queries.invoice(original.id())).isEqualTo(original);
        assertThat(basis()).isEqualTo(basis);
        assertThat(credit.amount()).isEqualTo(Money.won(-3_000));
        assertThat(debit.rootId()).isEqualTo(original.id());
        assertThat(voided.amount()).isEqualTo(remaining.negate());
        assertThat(voided.voidsId()).isEqualTo(original.id());
        assertThat(queries.effectiveInvoice(cycle)).isEmpty();
        assertThat(jdbc.sql("SELECT type FROM outbox_events ORDER BY type").query(String.class).list()).containsExactly(
                "INVOICE_ADJUSTED", "INVOICE_ADJUSTED", "INVOICE_ISSUED", "INVOICE_VOIDED");
    }

    @Test
    @TlaInvariant("R07.R07_01_InvoiceUnchanged")
    void R07_01_애플리케이션은_확정한_문서와_근거를_고칠_수_없다() {
        // 명세의 잘못된 설계 editinvoice: 감액하면서 원본 금액을 고친다.
        finalize(planned(plan(1, START, 2)).id(), term(null), null, null);
        for (String sql : List.of("UPDATE invoices SET amount = amount - 3000", "UPDATE invoice_lines SET amount = 0",
                "UPDATE pricing_snapshots SET input = '{}'")) {
            assertThatThrownBy(() -> jdbc.sql(sql).update()).hasStackTraceContaining("permission denied");
        }
    }

    @Test
    void 대체_청구는_취소된_청구에_한_번만_만든다() {
        CycleId cycle = planned(plan(1, START, 2)).id();
        Invoice original = finalize(cycle, term(null), null, null);
        PricedCharge charge = price(plan(1, START, 2), null, 0);
        assertCode(ErrorCode.INVALID_STATE, () -> run(context ->
                commands.addReplacement(context, original.id(), START.plusDays(7), charge, "정정")));

        // 취소와 재발행은 한 거래에서 한다. 저장 시각이 같아도 만든 순서로 나온다.
        Invoice replacement = run(context -> {
            commands.addVoidNote(context, original.id(), original.amount(), "오류");
            return commands.addReplacement(context, original.id(), START.plusDays(7), charge, "정정");
        });

        assertThat(replacement.replacesId()).isEqualTo(original.id());
        assertThat(replacement.rootId()).isEqualTo(original.id());
        assertThat(queries.effectiveInvoice(cycle)).contains(replacement);
        assertThat(queries.invoicesOf(cycle)).extracting(Invoice::kind)
                .containsExactly(Invoice.Kind.ORIGINAL, Invoice.Kind.VOID_NOTE, Invoice.Kind.REPLACEMENT);
        assertCode(ErrorCode.INVALID_STATE, () -> run(context ->
                commands.addReplacement(context, original.id(), START.plusDays(7), charge, "또")));
        assertCode(ErrorCode.INVALID_STATE, () -> run(context ->
                commands.addVoidNote(context, original.id(), Money.ZERO, "또")));
    }

    @Test
    void 확정하지_않은_회차와_0원_이하와_사유_없는_조정은_거부한다() {
        CycleId cycle = planned(plan(1, START, 2)).id();
        assertCode(ErrorCode.INVALID_STATE, () -> run(context -> commands.addCreditNote(context, cycle, Money.won(1), "사유")));
        finalize(cycle, term(null), null, null);
        assertCode(ErrorCode.INVALID_REQUEST, () -> run(context -> commands.addCreditNote(context, cycle, Money.ZERO, "사유")));
        assertCode(ErrorCode.INVALID_REQUEST, () -> run(context -> commands.addCreditNote(context, cycle, Money.won(1), " ")));
        assertCode(ErrorCode.INVALID_REQUEST, () -> run(context ->
                commands.addDebitNote(context, cycle, START, List.<InvoiceLine>of(), "사유")));
    }

    @Test
    void 잠그지_않은_고객의_회차는_다룰_수_없다() {
        CycleId cycle = planned(plan(1, START, 2)).id();
        finalize(cycle, term(null), null, null);
        assertThatThrownBy(() -> operations.execute(command(CustomerId.newId()), Invoice.class,
                context -> commands.addCreditNote(context, cycle, Money.won(1), "사유")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(queries.invoicesOf(cycle)).hasSize(1);
    }

    @Test
    void 요금제_변경의_금액은_한_번만_기록한다() {
        var change = ChangeId.newId();
        jdbc.sql("""
                INSERT INTO scheduled_changes (id, subscription_id, type, timing, target, effective_date, status, preview,
                                               preview_digest, reason, requested_by, created_at)
                VALUES (?, ?, 'PLAN', 'NEXT_CYCLE', '{}', '2026-04-02', 'SCHEDULED', '{}', 'd', '사유', 'kim', now())""")
                .params(change.value(), subscription.value()).update();
        Runnable record = () -> run(context -> {
            commands.recordPlanChange(context, change, PlanChangeKind.NEXT_CYCLE, Money.won(-2_000), null);
            return null;
        });
        record.run();
        assertCode(ErrorCode.INVALID_STATE, record::run);
    }

    private String basis() {
        return jdbc.sql("SELECT input::text || output::text FROM pricing_snapshots").query(String.class).single();
    }

    private CyclePlan plan(int number, LocalDate start, int anchor) {
        return calculator.plan(number, start, anchor, POLICY);
    }

    private BillingCycle planned(CyclePlan plan) {
        return operations.execute(command(customer), BillingCycle.class,
                context -> commands.upsertPlanned(context, subscription, plan));
    }

    private Invoice finalize(CycleId cycle, SubscriptionTerm term, Integer ordinal, DiscountPolicy discount) {
        PricedCharge charge = price(queries.cycle(cycle).plan(), discount, ordinal == null ? 1 : ordinal);
        return run(context -> commands.finalizeCycle(context, cycle, term, ordinal, context.today().plusDays(7), charge));
    }

    private Invoice run(Function<OperationContext, Invoice> work) {
        return operations.execute(command(customer), Invoice.class, work::apply);
    }

    private static OperationCommand command(CustomerId customer) {
        return new OperationCommand(OperationType.FINALIZE_CYCLE, UUID.randomUUID().toString(), Map.of(),
                Actor.system("test"), customer, null, null);
    }

    private PricedCharge price(CyclePlan cycle, DiscountPolicy discount, int ordinal) {
        return calculator.price(planVersion(10_000), discount, ordinal, cycle);
    }

    private static PlanVersion planVersion(long price) {
        return new PlanVersion(PlanVersionId.newId(), PlanId.newId(), 1, Money.won(price),
                PlanVersion.Audience.ALL_SUBSCRIBERS, START, true);
    }

    private SubscriptionTerm term(PolicyVersionId discount) {
        UUID id = jdbc.sql("SELECT id FROM subscription_terms WHERE subscription_id = ?").param(subscription.value())
                .query(UUID.class).single();
        return new SubscriptionTerm(id, PlanVersionId.newId(), PolicyVersionId.newId(), discount, PolicyVersionId.newId(), START);
    }

    private static void assertCode(ErrorCode code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
}
