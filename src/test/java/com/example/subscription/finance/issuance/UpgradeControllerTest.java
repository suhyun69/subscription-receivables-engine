package com.example.subscription.finance.issuance;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import com.example.subscription.common.id.SubscriptionId;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@AutoConfigureMockMvc
class UpgradeControllerTest extends IssuanceTestSupport {

    @Autowired
    MockMvc mvc;

    @Test
    void 고객이_예상_결과를_확인하고_바로_올린다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        String preview = mvc.perform(post("/subscriptions/{id}/changes/preview", id).with(customerToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\": \"PLAN\", \"timing\": \"IMMEDIATE\", \"planVersionId\": \"%s\"}".formatted(premium)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String body = "{\"planVersionId\": \"%s\", \"previewDigest\": \"%s\", \"reason\": \"올리기\"}"
                .formatted(premium, JsonPath.<String>read(preview, "$.digest"));

        mvc.perform(post("/subscriptions/{id}/upgrades", id).with(customerToken())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        mvc.perform(post("/subscriptions/{id}/upgrades", id).with(customerToken()).header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.amount.amount").value(2_000))
                .andExpect(jsonPath("$.dueDate").value("2026-03-09"));
        mvc.perform(post("/subscriptions/{id}/upgrades", id).with(customerToken()).header("Idempotency-Key", "k2")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"올리기\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
    }

    private RequestPostProcessor customerToken() {
        return jwt().jwt(token -> token.subject("customer").claim("roles", List.of("CUSTOMER"))
                .claim("customer_id", customer.toString()));
    }
}
