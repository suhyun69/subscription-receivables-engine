package com.example.subscription.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.SubscriptionId;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@AutoConfigureMockMvc
class SubscriptionControllerTest extends SubscriptionTestSupport {

    @Autowired
    MockMvc mvc;
    @Autowired
    JsonMapper json;

    @Test
    void 미리보고_예약하고_취소한다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        String request = "\"type\": \"CANCEL\", \"timing\": \"NEXT_CYCLE\"";
        JsonNode preview = body(send("/subscriptions/{id}/changes/preview", "{" + request + "}", asCustomer(), id));
        assertThat(preview.at("/preview/effectiveDate").asString()).isEqualTo("2026-04-02");

        String confirmed = "{%s, \"previewDigest\": \"%s\", \"reason\": \"이사\"}".formatted(request, preview.get("digest").asString());
        JsonNode change = body(send("/subscriptions/{id}/changes", confirmed, asCustomer(), id)
                .andExpect(jsonPath("$.status").value("SCHEDULED")));

        send("/subscriptions/{id}/changes/{change}/cancel", "{\"reason\": \"계속 이용\"}", asCustomer(), id,
                change.at("/id/value").asString()).andExpect(jsonPath("$.status").value("WITHDRAWN"));
        mvc.perform(get("/subscriptions/{id}", id).with(asCustomer())).andExpect(status().isOk())
                .andExpect(jsonPath("$.subscription.status").value("ACTIVE"))
                .andExpect(jsonPath("$.changes.length()").value(1));
    }

    @Test
    void 확인하지_않은_결과로는_예약할_수_없고_보류_목록은_담당자만_본다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        send("/subscriptions/{id}/changes",
                "{\"type\": \"PAUSE\", \"timing\": \"NEXT_CYCLE\", \"previewDigest\": \"x\", \"reason\": \"휴가\"}", asCustomer(), id)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PREVIEW_STALE"));
        mvc.perform(get("/admin/held-changes").with(asCustomer())).andExpect(status().isForbidden());
        mvc.perform(get("/admin/held-changes").with(asOperator())).andExpect(status().isOk());
    }

    @Test
    void 보류된_변경의_새_결과를_보고_다시_확인하면_적용된다() throws Exception {
        SubscriptionId id = startedWithFirstCycle();
        String change = heldAnchorChange(id).id().value().toString();
        JsonNode preview = body(mvc.perform(get("/subscriptions/{id}/changes/{change}/preview", id, change).with(asCustomer()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.preview.effectiveDate").value("2026-04-02")));
        send("/subscriptions/{id}/changes/{change}/reconfirm", "{\"previewDigest\": \"x\", \"reason\": \"확인\"}", asCustomer(), id, change)
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PREVIEW_STALE"));
        send("/subscriptions/{id}/changes/{change}/reconfirm",
                "{\"previewDigest\": \"%s\", \"reason\": \"확인\"}".formatted(preview.get("digest").asString()), asCustomer(), id, change)
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("APPLIED"));
    }

    @Test
    void 운영자가_시작하고_정지하고_푼다() throws Exception {
        String request = """
                {"customerId": "%s", "planVersionId": "%s", "billingPolicyId": "%s", "dunningPolicyId": "%s", "reason": "가입"}"""
                .formatted(customer, basic, billingPolicy, dunningPolicy);
        String id = body(send("/subscriptions", request, asOperator()).andExpect(status().isOk())).at("/id/value").asString();
        send("/admin/subscriptions/{id}/suspend", "{\"reason\": \"제한\"}", asOperator(), id)
                .andExpect(jsonPath("$.status").value("SUSPENDED"));
        send("/admin/subscriptions/{id}/restore", "{\"reason\": \"해제\"}", asOperator(), id)
                .andExpect(jsonPath("$.status").value("ACTIVE"));
        send("/admin/subscriptions/{id}/suspend", "{\"reason\": \"제한\"}", asCustomer(), id).andExpect(status().isForbidden());
    }

    private ResultActions send(String path, String content, RequestPostProcessor user, Object... ids) throws Exception {
        return mvc.perform(post(path, ids).with(user).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    private RequestPostProcessor asCustomer() {
        return jwt().jwt(token -> token.subject("customer").claim("roles", List.of("CUSTOMER"))
                .claim("customer_id", customer.toString()));
    }

    private static RequestPostProcessor asOperator() {
        return jwt().jwt(token -> token.subject("kim").claim("roles", List.of("SUBSCRIPTION_OPERATOR")));
    }
}
