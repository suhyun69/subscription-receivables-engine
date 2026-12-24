package com.example.subscription.payment.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.integration.application.port.InboxHandler;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.PaymentProcessor;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.payment.application.port.PaymentProvider.ChargeRequest;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestData;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

/** 고객과 담당자의 결제 API, 결제사 웹훅. */
@IntegrationTest
@AutoConfigureMockMvc
@Import(LedgerScenario.class)
class PaymentApiTest {

    private static final String TOKEN = "tok-secret-1";

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    MockMvc mvc;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    TestData data;
    @Autowired
    CollectionSchedule schedule;
    @Autowired
    PaymentProcessor processor;
    @Autowired
    FakePaymentProvider provider;
    @Autowired
    @Qualifier("paymentWebhookHandler")
    InboxHandler webhook;
    @Autowired
    JsonMapper json;
    @Autowired
    JdbcClient jdbc;

    @Test
    void 고객은_본인의_수단을_등록하고_본인의_청구만_낸다() throws Exception {
        ReceivableId id = opened();
        change("fake", TOKEN, "국민 **** 1234").andExpect(status().isOk())
                .andExpect(jsonPath("$.maskedDisplay").value("국민 **** 1234")).andExpect(content().string(not(containsString(TOKEN))));
        mvc.perform(get("/payment-methods/current").with(me())).andExpect(status().isOk())
                .andExpect(content().string(not(containsString(TOKEN))));
        pay(id, customer(CustomerId.newId())).andExpect(status().isNotFound());
        pay(id, staff("COLLECTION_OPERATOR")).andExpect(status().isForbidden());
        pay(id, me()).andExpect(status().isOk()).andExpect(jsonPath("$.outcome").value("SUCCEEDED"))
                .andExpect(jsonPath("$.amount.amount").value(10_000));
        UUID attempt = jdbc.sql("SELECT id FROM payment_attempts").query(UUID.class).single();
        mvc.perform(get("/payments/{id}", attempt).with(me())).andExpect(status().isOk());
        mvc.perform(get("/payments/{id}", attempt).with(customer(CustomerId.newId()))).andExpect(status().isNotFound());
    }

    @Test
    void 카드번호를_저장하지_않고_토큰은_결제수단에만_있다() throws Exception {
        change("fake", "4111 1111 1111 1111", "카드").andExpect(status().isBadRequest());
        change("fake", TOKEN, "4111-1111-1111-1111").andExpect(status().isBadRequest());
        change("other", TOKEN, "국민 **** 1234").andExpect(status().isBadRequest());
        assertThat(count("payment_methods")).isZero();

        change("fake", TOKEN, "국민 **** 1234").andExpect(status().isOk());
        opened();
        processor.collectDue();
        for (String table : List.of("audit_logs", "outbox_events", "idempotency_records", "financial_operations",
                "payment_attempts", "receipts")) {
            assertThat(count(table + " t WHERE t::text LIKE '%" + TOKEN + "%'")).as(table).isZero();
        }
    }

    @Test
    void R04_03_담당자는_예정일과_시도별_결과와_남은_금액을_저장된_값_그대로_본다() throws Exception {
        change("fake", TOKEN, "국민 **** 1234");
        ReceivableId id = opened();
        provider.willRespond(Behavior.DECLINE_LIMIT);
        processor.collectDue();
        mvc.perform(get("/admin/dunning-cases").param("status", "WAITING_RETRY").param("customerId", customer.toString())
                .with(staff("SUPPORT_READONLY"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].collection.receivableId.value").value(id.toString()))
                .andExpect(jsonPath("$[0].collection.nextAttemptOn").value("2026-03-03"))
                .andExpect(jsonPath("$[0].collection.attemptsSent").value(1))
                .andExpect(jsonPath("$[0].collection.maxAttempts").value(4))
                .andExpect(jsonPath("$[0].remaining.amount").value(10_000))
                .andExpect(jsonPath("$[0].attempts[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].attempts[0].failureClass").value("LIMIT_EXCEEDED"))
                .andExpect(content().string(not(containsString(TOKEN))));
        mvc.perform(get("/admin/dunning-cases").param("after", id.toString()).with(staff("FINANCE_OPERATOR")))
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/admin/dunning-cases").with(me())).andExpect(status().isForbidden());

        String stop = "/admin/dunning-cases/" + id + "/stop";
        send(stop, "{\"reason\": \"\"}", staff("COLLECTION_OPERATOR")).andExpect(status().isBadRequest());
        send(stop, "{\"reason\": \"고객 요청\"}", staff("SUPPORT_READONLY")).andExpect(status().isForbidden());
        send(stop, "{\"reason\": \"고객 요청\"}", staff("COLLECTION_OPERATOR")).andExpect(status().isOk())
                .andExpect(jsonPath("$.collection.status").value("STOPPED"))
                .andExpect(jsonPath("$.collection.stopReason").value("고객 요청"));
    }

    @Test
    void 담당자가_미확인_결제의_결과를_증빙으로_확정한다() throws Exception {
        change("fake", TOKEN, "국민 **** 1234");
        opened();
        provider.willRespond(Behavior.KEEP_PROCESSING);
        processor.collectDue();
        UUID attempt = jdbc.sql("SELECT id FROM payment_attempts").query(UUID.class).single();
        send("/admin/payments/" + attempt + "/confirm", """
                {"charged": true, "txnId": "t-1", "occurredAt": "2026-03-02T00:59:00Z", "proofRef": "화면", "reason": "확인"}""",
                staff("COLLECTION_OPERATOR")).andExpect(status().isOk()).andExpect(jsonPath("$.remaining.amount").value(0));
    }

    @Test
    void 재무_담당자가_결제사에_있는_사라진_결제를_수납으로_등록한다() throws Exception {
        ReceivableId id = opened();
        provider.charge(new ChargeRequest(id + "-1", TOKEN, Money.won(10_000)));
        String path = "/admin/dunning-cases/" + id + "/lost-payments";
        String body = "{\"paymentRequestKey\": \"%s-1\", \"reason\": \"복원 뒤 대조\"}".formatted(id);
        send(path, body, staff("COLLECTION_OPERATOR")).andExpect(status().isForbidden());
        send(path, "{\"reason\": \"복원\"}", staff("FINANCE_OPERATOR")).andExpect(status().isBadRequest());
        send(path, body, staff("FINANCE_OPERATOR")).andExpect(status().isOk()).andExpect(jsonPath("$.created").value(true))
                .andExpect(jsonPath("$.amount.amount").value(10_000)).andExpect(jsonPath("$.remaining.amount").value(0));
        send(path, body, staff("FINANCE_OPERATOR")).andExpect(status().isOk()).andExpect(jsonPath("$.created").value(false));
        assertThat(count("receipts")).isEqualTo(1);
    }

    @Test
    void 웹훅은_요청_번호만_믿고_결제사에_다시_조회한다() throws Exception {
        change("fake", TOKEN, "국민 **** 1234");
        opened();
        provider.willRespond(Behavior.KEEP_PROCESSING);
        processor.collectDue();
        String requestKey = jdbc.sql("SELECT provider_request_key FROM payment_attempts").query(String.class).single();
        InboxMessage message = message("fake", "PAYMENT", requestKey);
        // 내용이 성공이라고 해도 조회해서 모르면 반영하지 않고 나중에 다시 한다.
        assertThatThrownBy(() -> webhook.handle(message)).isInstanceOf(IllegalStateException.class);
        assertThat(count("receipts")).isZero();
        provider.finish("charge:" + requestKey);
        assertThat(webhook.handle(message)).isEqualTo(Outcome.PROCESSED);
        assertThat(webhook.handle(message)).isEqualTo(Outcome.PROCESSED);
        assertThat(count("receipts")).isEqualTo(1);
        assertThat(webhook.handle(message("fake", "PAYMENT", "없는 번호"))).isEqualTo(Outcome.NEEDS_REVIEW);

        assertThat(webhook.supports(message)).isTrue();
        assertThat(webhook.supports(message("fake", "REFUND", requestKey))).isFalse();
        assertThat(webhook.supports(message("bank", "PAYMENT", requestKey))).isFalse();
    }

    private InboxMessage message(String source, String type, String requestKey) {
        return new InboxMessage(source, UUID.randomUUID().toString(), json.readTree(
                "{\"type\": \"%s\", \"requestKey\": \"%s\", \"status\": \"SUCCEEDED\"}".formatted(type, requestKey)), Instant.EPOCH);
    }

    private ReceivableId opened() {
        ReceivableId id = scenario.opened(customer, 10_000);
        var policy = data.policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}");
        scenario.run(customer, null, context -> {
            schedule.open(context, id, customer, policy, LocalDate.of(2026, 3, 2));
            return null;
        });
        return id;
    }

    private ResultActions change(String providerCode, String token, String display) throws Exception {
        return send("/payment-methods", json.writeValueAsString(Map.of("provider", providerCode, "token", token,
                "maskedDisplay", display)), me());
    }

    private ResultActions pay(ReceivableId id, RequestPostProcessor as) throws Exception {
        return send("/receivables/" + id + "/payments", "{}", as);
    }

    private ResultActions send(String path, String body, RequestPostProcessor as) throws Exception {
        return mvc.perform(post(path).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(body).with(as));
    }

    private RequestPostProcessor me() {
        return customer(customer);
    }

    private static RequestPostProcessor customer(CustomerId id) {
        return jwt().jwt(token -> token.subject("customer-1").claim("roles", List.of("CUSTOMER"))
                .claim("customer_id", id.toString()));
    }

    private static RequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject("kim").claim("roles", List.of(role)));
    }

    private long count(String from) {
        return jdbc.sql("SELECT count(*) FROM " + from).query(Long.class).single();
    }
}
