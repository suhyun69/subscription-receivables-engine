package com.example.subscription.collections.adapter.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.example.subscription.testing.IntegrationTest;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
class ReceiptControllerTest {

    private static final RequestPostProcessor OPERATOR = as("kim", "COLLECTION_OPERATOR");

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;

    @Test
    void R05_02_수납의_근거를_보여_주고_입금자를_모르면_모른다고_표시한다() throws Exception {
        String id = id(register("k1", "txn", 3_000).andExpect(status().isOk()));
        mvc.perform(get("/admin/receipts/{id}", id).with(as("choi", "FINANCE_OPERATOR"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.customerIdentified").value(false))
                .andExpect(jsonPath("$.receipt.customerId").isEmpty())
                .andExpect(jsonPath("$.receipt.receivedAt").value("2026-02-27T03:00:00Z"))
                .andExpect(jsonPath("$.receipt.method").value("BANK_TRANSFER"))
                .andExpect(jsonPath("$.receipt.source").value("bank"))
                .andExpect(jsonPath("$.receipt.sourceAccount").value("account-1"))
                .andExpect(jsonPath("$.receipt.externalTxnId").value("txn"))
                .andExpect(jsonPath("$.receipt.gross.amount").value(3_000))
                .andExpect(jsonPath("$.proofRef").value("proof-1"))
                .andExpect(jsonPath("$.unallocated.amount").value(3_000));
        // 등록한 날이 아니라 입금된 날에 일어난 거래로 남는다.
        assertThat(jdbc.sql("SELECT occurred_on::text FROM receipt_movements").query(String.class).single()).isEqualTo("2026-02-27");
    }

    @Test
    void 입금자를_확인하면_모르는_수납_목록에서_빠지고_고객의_수납으로_보인다() throws Exception {
        String id = id(register("k1", "txn", 3_000));
        mvc.perform(get("/admin/receipts").with(OPERATOR)).andExpect(jsonPath("$[0].receipt.id.value").value(id));

        UUID customer = UUID.randomUUID();
        match(id, "m0", "{\"customerId\": \"%s\"}".formatted(customer)).andExpect(status().isBadRequest());
        String body = "{\"customerId\": \"%s\", \"reason\": \"통화로 확인\"}".formatted(customer);
        match(id, "m1", body).andExpect(status().isOk()).andExpect(jsonPath("$.customerIdentified").value(true));
        match(id, "m1", body).andExpect(status().isOk());
        match(id, "m2", body).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("INVALID_STATE"));

        mvc.perform(get("/admin/receipts").with(OPERATOR)).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/admin/receipts").param("customerId", customer.toString()).with(OPERATOR))
                .andExpect(jsonPath("$[0].receipt.id.value").value(id));
    }

    @Test
    void 다른_요청_번호로_같은_입금을_등록해도_같은_수납을_돌려준다() throws Exception {
        String id = id(register("k1", "txn", 3_000));
        assertThat(id(register("k2", "txn", 3_000).andExpect(status().isOk()))).isEqualTo(id);
        register("k3", "txn", 2_000).andExpect(status().isConflict());
        register("k1", "txn-2", 3_000).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
    }

    @Test
    void 권한이_없거나_카드_결제이거나_필요한_값이_없으면_거부한다() throws Exception {
        String valid = body("txn", 3_000);
        post(as("park", "SUPPORT_READONLY"), "k", valid).andExpect(status().isForbidden());
        post(as("choi", "FINANCE_OPERATOR"), "k", valid).andExpect(status().isForbidden());
        post(OPERATOR, "k", valid.replace("BANK_TRANSFER", "CARD")).andExpect(status().isBadRequest());
        post(OPERATOR, "k", valid.replace("proof-1", "")).andExpect(status().isBadRequest());
        post(OPERATOR, "k", valid.replace("3000", "0")).andExpect(status().isBadRequest());
        post(OPERATOR, "k", "{}").andExpect(status().isBadRequest());
        // 아직 오지 않은 날의 입금은 확인된 입금이 아니다.
        post(OPERATOR, "k", valid.replace("2026-02-27", "2026-03-04")).andExpect(status().isBadRequest());
        mvc.perform(get("/admin/receipts").with(as("park", "SUPPORT_READONLY"))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/receipts/{id}", UUID.randomUUID()).with(OPERATOR)).andExpect(status().isNotFound());
        assertThat(jdbc.sql("SELECT count(*) FROM receipts").query(Long.class).single()).isZero();
    }

    @Test
    void 취소되지_않은_수납이나_없는_수납을_지정하거나_사유가_없으면_다시_등록하지_않는다() throws Exception {
        String original = id(register("k1", "txn", 3_000));
        assertThat(original).isNotNull();
        String again = body("txn", 3_000).replace("{", "{\"replacesReceiptId\": \"%s\", \"reason\": \"고객 정정\", ");
        post(OPERATOR, "k2", again.formatted(original)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        post(OPERATOR, "k3", again.formatted(UUID.randomUUID())).andExpect(status().isNotFound());
        post(OPERATOR, "k4", again.formatted(original).replace("고객 정정", " ")).andExpect(status().isBadRequest());
        mvc.perform(get("/admin/receipts/{id}", original).with(OPERATOR)).andExpect(jsonPath("$.cancelled").value(false))
                .andExpect(jsonPath("$.replaces").isEmpty());
        assertThat(jdbc.sql("SELECT count(*) FROM receipts").query(Long.class).single()).isEqualTo(1);
    }

    private ResultActions register(String key, String transaction, long amount) throws Exception {
        return post(OPERATOR, key, body(transaction, amount));
    }

    private ResultActions match(String id, String key, String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders
                .post("/admin/receipts/{id}/match", id).with(OPERATOR).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private ResultActions post(RequestPostProcessor actor, String key, String body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders
                .post("/admin/receipts").with(actor).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static String body(String transaction, long amount) {
        return """
                {"method": "BANK_TRANSFER", "source": "bank", "sourceAccount": "account-1", "externalTxnId": "%s",
                 "proofRef": "proof-1", "receivedAt": "2026-02-27T03:00:00Z", "amount": %d}""".formatted(transaction, amount);
    }

    private static String id(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(), "$.receipt.id.value");
    }

    private static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }
}
