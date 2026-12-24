package com.example.subscription.billing.adapter.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
class BillingControllerTest {

    private static final LocalDate START = LocalDate.of(2026, 3, 2);

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    MockMvc mvc;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MutableClock clock;
    @Autowired
    Operations operations;
    @Autowired
    BillingCommands commands;
    @Autowired
    BillingQueries queries;
    @Autowired
    CycleCalculator calculator;
    @Autowired
    SubscriptionQueries subscriptions;
    @Autowired
    CatalogQueries catalog;

    SubscriptionId subscription;

    @BeforeEach
    void setUp() {
        subscription = data.subscription(customer, START);
    }

    @Test
    @TlaInvariant({"R02.R02_03_CollectDateOnly", "R03.R03_01_NumberStable"})
    void R02_03_R03_01_확정하기_전에_예정일을_옮겨도_이용기간과_납부기한과_번호는_그대로다() throws Exception {
        BillingCycle before = planNext("p1");
        move(before, "2026-03-05", "m1").andExpect(status().isOk());

        assertOnlyCollectionDateMoved(before, LocalDate.of(2026, 3, 5));
        // 날짜를 다시 계산해도 옮긴 예정일과 회차 번호가 남는다.
        BillingCycle again = planNext("p2");
        assertThat(again.id()).isEqualTo(before.id());
        assertOnlyCollectionDateMoved(before, LocalDate.of(2026, 3, 5));
        assertThat(queries.cyclesOf(subscription)).hasSize(1);
    }

    @Test
    @TlaInvariant("R02.R02_03_CollectDateOnly")
    void R02_03_확정한_회차의_예정일을_옮겨도_이용기간과_납부기한은_그대로다() throws Exception {
        BillingCycle before = finalizedCycle();
        ReceivableId receivable = data.receivable(before.id(), Money.won(10_000));

        move(before, "2026-03-09", "m1").andExpect(status().isOk())
                .andExpect(jsonPath("$.plan.collectionDate").value("2026-03-09"));

        assertOnlyCollectionDateMoved(before, LocalDate.of(2026, 3, 9));
        assertThat(jdbc.sql("SELECT due_date FROM receivables WHERE id = ?").param(receivable.value())
                .query(LocalDate.class).single()).isEqualTo(before.plan().dueDate());
        assertThat(jdbc.sql("SELECT reason FROM audit_logs WHERE action = 'COLLECTION_DATE_MOVED'")
                .query(String.class).single()).isEqualTo("고객 요청");
    }

    /** 잘못된 설계 latecollect: 납부기한 뒤로 옮겨, 결제를 시도하기도 전에 연체가 된다. */
    @Test
    @TlaInvariant("R02.R02_03_CollectByDue")
    void R02_03_예정일은_납부기한_당일까지만_옮긴다() throws Exception {
        BillingCycle planned = planNext("p1");
        move(planned, "2026-03-10", "m1").andExpect(status().isBadRequest());
        move(planned, "2026-03-09", "m2").andExpect(status().isOk());
        move(queries.cycle(planned.id()), "2026-03-02", "m3").andExpect(status().isOk());

        BillingCycle issued = finalizedCycle();
        ReceivableId receivable = data.receivable(issued.id(), Money.won(10_000));
        move(issued, "2026-03-10", "m4").andExpect(status().isBadRequest());
        assertThat(queries.cycle(issued.id())).isEqualTo(issued);
        // 추가 청구로 기한이 늦춰졌으면 채권의 기한까지다(Q33).
        jdbc.sql("UPDATE receivables SET due_date = '2026-03-20' WHERE id = ?").param(receivable.value()).update();
        move(issued, "2026-03-21", "m5").andExpect(status().isBadRequest());
        move(issued, "2026-03-20", "m6").andExpect(status().isOk());
    }

    @Test
    void 예정일은_권한이_있고_버전이_같고_지나지_않은_날일_때만_옮긴다() throws Exception {
        BillingCycle cycle = planNext("p1");
        move(cycle, "2026-03-01", "m1").andExpect(status().isBadRequest());
        mvc.perform(moveRequest(cycle, "2026-03-05", "m2").with(as("park", "SUPPORT_READONLY"))).andExpect(status().isForbidden());
        move(cycle, "2026-03-05", "m3").andExpect(status().isOk());
        move(cycle, "2026-03-06", "m4").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        // 같은 요청을 다시 보내면 이전 결과를 받는다.
        move(cycle, "2026-03-05", "m3").andExpect(status().isOk());
    }

    @Test
    void 결제할_금액이_없는_회차의_예정일은_옮길_수_없다() throws Exception {
        BillingCycle cycle = finalizedCycle();
        data.receivable(cycle.id(), Money.ZERO);
        move(cycle, "2026-03-05", "m1").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));
        assertThat(queries.cycle(cycle.id())).isEqualTo(cycle);
    }

    @Test
    void R02_01_다섯_날짜를_따로_보이고_실제_납부일은_수납이_있을_때만_있다() throws Exception {
        BillingCycle cycle = finalizedCycle();
        ReceivableId receivable = data.receivable(cycle.id(), Money.won(10_000));
        String issued = "$.issued[0]";
        overview().andExpect(jsonPath(issued + ".plan.period.start").value("2026-03-02"))
                .andExpect(jsonPath(issued + ".plan.period.end").value("2026-04-02"))
                .andExpect(jsonPath(issued + ".plan.billingDate").value("2026-03-02"))
                .andExpect(jsonPath(issued + ".plan.collectionDate").value("2026-03-02"))
                .andExpect(jsonPath(issued + ".dueDate").value("2026-03-09"))
                .andExpect(jsonPath(issued + ".paidOn", hasSize(0)));

        ReceiptId receipt = data.receipt(customer, Money.won(4_000));
        jdbc.sql("""
                INSERT INTO allocations (id, receipt_id, receivable_id, customer_id, amount, reason, actor_id, operation_id,
                                         posting_date, recorded_at)
                VALUES (?, ?, ?, ?, 4000, '충당', 'kim', ?, '2026-03-02', now())""")
                .params(UUID.randomUUID(), receipt.value(), receivable.value(), customer.value(), data.operation().value())
                .update();
        String received = jdbc.sql("SELECT (received_at AT TIME ZONE 'Asia/Seoul')::date::text FROM receipts")
                .query(String.class).single();
        overview().andExpect(jsonPath(issued + ".paidOn", hasSize(1))).andExpect(jsonPath(issued + ".paidOn[0]").value(received));
    }

    @Test
    void R02_08_예정액과_확정액과_산정_근거를_나눠_보인다() throws Exception {
        BillingCycle cycle = finalizedCycle();
        Invoice invoice = queries.effectiveInvoice(cycle.id()).orElseThrow();
        jdbc.sql("UPDATE subscriptions SET next_cycle_number = 2, next_service_start = '2026-04-02', anchor_day = 15 WHERE id = ?")
                .param(subscription.value()).update();

        // 다음 회차는 4/2~4/15의 13일을 3/15~4/15의 31일로 나눈 4,194원이다.
        overview().andExpect(jsonPath("$.issued", hasSize(1)))
                .andExpect(jsonPath("$.issued[0].amount.amount").value(10_000))
                .andExpect(jsonPath("$.issued[0].documents[0].lines[0].type").value("PLAN_FEE"))
                .andExpect(jsonPath("$.upcoming.plan.cycleNumber").value(2))
                .andExpect(jsonPath("$.upcoming.expected.total.amount").value(4_194))
                .andExpect(jsonPath("$.upcoming.expected.lines[1].denominatorDays").value(31))
                .andExpect(jsonPath("$.upcoming.pendingChange").value(false))
                .andExpect(jsonPath("$.upcoming.id").value(nullValue()));
        mvc.perform(get("/invoices/{id}", invoice.id().value()).with(asCustomer(customer))).andExpect(status().isOk())
                .andExpect(jsonPath("$.invoice.documentNo").value(invoice.documentNo()))
                .andExpect(jsonPath("$.basis.planPrice").value(10_000));
    }

    @Test
    void 예정액의_할인은_확정한_회차_다음_순번으로_계산한다() throws Exception {
        var discount = data.policy("DISCOUNT", "{\"percent\": 50, \"fixedAmount\": {\"amount\": 0}, \"cycles\": 1}");
        jdbc.sql("""
                INSERT INTO subscription_terms
                SELECT gen_random_uuid(), subscription_id, 2, plan_version_id, billing_policy_id, ?, dunning_policy_id,
                       effective_from, NULL, operation_id, now() FROM subscription_terms WHERE subscription_id = ?""")
                .params(discount.value(), subscription.value()).update();
        overview().andExpect(jsonPath("$.upcoming.expected.total.amount").value(5_000));

        CycleId id = planNext("plan").id();
        var term = subscriptions.termOn(subscription, START);
        var charge = calculator.price(catalog.planVersion(term.planVersionId()), catalog.discountPolicy(discount), 1,
                queries.cycle(id).plan());
        operations.execute(new OperationCommand(OperationType.FINALIZE_CYCLE, "finalize", id, Actor.system("test"), customer,
                null, null), Invoice.class, context -> commands.finalizeCycle(context, id, term, 1, START.plusDays(7), charge));
        jdbc.sql("UPDATE subscriptions SET next_cycle_number = 2, next_service_start = '2026-04-02' WHERE id = ?")
                .param(subscription.value()).update();
        overview().andExpect(jsonPath("$.upcoming.expected.total.amount").value(10_000));
    }

    @Test
    void 다른_고객의_회차와_청구서는_보이지_않는다() throws Exception {
        Invoice invoice = queries.effectiveInvoice(finalizedCycle().id()).orElseThrow();
        var stranger = asCustomer(CustomerId.newId());
        mvc.perform(get("/subscriptions/{id}/cycles", subscription.value()).with(stranger)).andExpect(status().isNotFound());
        mvc.perform(get("/invoices/{id}", invoice.id().value()).with(stranger)).andExpect(status().isNotFound());
    }

    @Test
    void 이용_중이_아니면_다음_회차가_없다() throws Exception {
        jdbc.sql("UPDATE subscriptions SET status = 'PAUSED' WHERE id = ?").param(subscription.value()).update();
        overview().andExpect(jsonPath("$.upcoming").value(nullValue()));
        mvc.perform(post("/admin/subscriptions/{id}/next-cycle", subscription.value()).header("Idempotency-Key", "p")
                .with(as("kim", "SUBSCRIPTION_OPERATOR"))).andExpect(status().isConflict());
    }

    private void assertOnlyCollectionDateMoved(BillingCycle before, LocalDate collectionDate) {
        BillingCycle after = queries.cycle(before.id());
        assertThat(after.plan().collectionDate()).isEqualTo(collectionDate);
        assertThat(after.plan()).usingRecursiveComparison().ignoringFields("collectionDate").isEqualTo(before.plan());
    }

    private BillingCycle planNext(String key) throws Exception {
        mvc.perform(post("/admin/subscriptions/{id}/next-cycle", subscription.value()).header("Idempotency-Key", key)
                .with(as("kim", "SUBSCRIPTION_OPERATOR"))).andExpect(status().isOk());
        return queries.cyclesOf(subscription).getFirst();
    }

    /** 거래 2-1이 하는 확정을 대신한다. 채권은 테스트가 따로 만든다. */
    private BillingCycle finalizedCycle() throws Exception {
        CycleId id = planNext("plan").id();
        var term = subscriptions.termOn(subscription, START);
        var charge = calculator.price(catalog.planVersion(term.planVersionId()), null, 0, queries.cycle(id).plan());
        operations.execute(new OperationCommand(OperationType.FINALIZE_CYCLE, "finalize", id, Actor.system("test"), customer,
                null, null), Invoice.class, context -> commands.finalizeCycle(context, id, term, null, START.plusDays(7), charge));
        return queries.cycle(id);
    }

    private ResultActions move(BillingCycle cycle, String date, String key) throws Exception {
        return mvc.perform(moveRequest(cycle, date, key).with(as("kim", "SUBSCRIPTION_OPERATOR")));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder moveRequest(BillingCycle cycle,
            String date, String key) {
        return post("/admin/cycles/{id}/collection-date", cycle.id().value()).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"collectionDate": "%s", "expectedVersion": %d, "reason": "고객 요청"}""".formatted(date, cycle.version()));
    }

    private ResultActions overview() throws Exception {
        return mvc.perform(get("/subscriptions/{id}/cycles", subscription.value()).with(asCustomer(customer)))
                .andExpect(status().isOk());
    }

    private static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }

    private static RequestPostProcessor asCustomer(CustomerId customer) {
        return jwt().jwt(token -> token.subject("customer").claim("roles", List.of("CUSTOMER"))
                .claim("customer_id", customer.value().toString()));
    }
}
