package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@AutoConfigureMockMvc
class AdjustmentControllerTest extends AdjustmentFixture {

    private static final RequestPostProcessor OPERATOR = as("kim", "FINANCE_OPERATOR");
    private static final RequestPostProcessor APPROVER = as("lee", "APPROVER");

    @Autowired
    MockMvc mvc;
    @Autowired
    JsonMapper json;

    @Test
    void 감액을_요청하고_예상_결과를_확인한_뒤_승인받아_실행한다() throws Exception {
        ReceivableId id = issued(10_000);
        paid(id, 10_000, 10_000);

        String approval = approvalId(send("/admin/receivables/" + id + "/adjustments", OPERATOR, "k1",
                "{\"amount\": 3000, \"reason\": \"장애 보상\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("CREDIT")).andExpect(jsonPath("$.status").value("PENDING")));
        mvc.perform(get("/admin/approvals/{id}/effect", approval).with(APPROVER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.before.principal.amount").value(10_000))
                .andExpect(jsonPath("$.releasedAllocation.amount").value(3_000))
                .andExpect(jsonPath("$.reversedWriteOff.amount").value(0))
                .andExpect(jsonPath("$.after.principal.amount").value(7_000))
                .andExpect(jsonPath("$.after.balance.amount").value(0));
        decideAndRun(approval);

        assertAmounts(id, 7_000, 7_000, 0);
        mvc.perform(get("/admin/approvals/{id}/effect", approval).with(APPROVER)).andExpect(status().isConflict());
    }

    @Test
    void 같은_요청_번호로_다시_요청하면_금액이_바뀐_뒤에도_이전_요청을_돌려준다() throws Exception {
        ReceivableId id = issued(10_000);
        String path = "/admin/receivables/" + id + "/adjustments";
        String body = "{\"amount\": 3000, \"reason\": \"장애 보상\"}";
        String first = approvalId(send(path, OPERATOR, "k1", body));
        decideAndRun(first);
        assertThat(approvalId(send(path, OPERATOR, "k1", body).andExpect(status().isOk()))).isEqualTo(first);
        send(path, OPERATOR, "k1", "{\"amount\": 3001, \"reason\": \"장애 보상\"}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertAmounts(id, 7_000, 0, 0);
    }

    @Test
    void 상각하고_일부를_되돌린다() throws Exception {
        ReceivableId id = issued(10_000);
        decideAndRun(approvalId(send("/admin/receivables/" + id + "/writeoffs", OPERATOR, "k1",
                "{\"amount\": 10000, \"reason\": \"회수 불가\"}")));
        assertAmounts(id, 10_000, 0, 10_000);
        String writeOff = receivables.movements(id).getLast().id().toString();
        decideAndRun(approvalId(send("/admin/receivables/" + id + "/writeoffs/" + writeOff + "/reversals", OPERATOR, "k2",
                "{\"amount\": 2000, \"reason\": \"상각 후 입금\"}")));
        assertAmounts(id, 10_000, 0, 8_000);
    }

    @Test
    void 감액의_일부를_되돌리고_추가로_청구한다() throws Exception {
        ReceivableId id = issued(10_000);
        paid(id, 10_000, 10_000);
        String credit = credited(id, 3_000).toString();
        clock.moveTo(DUE.plusDays(1));
        String reversals = "/admin/receivables/" + id + "/adjustments/" + credit + "/reversals";
        String charges = "/admin/receivables/" + id + "/charges";
        String body = "{\"amount\": 2000, \"reason\": \"감액 착오\"}";

        String reversal = approvalId(send(reversals, OPERATOR, "k1", body).andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("REVERSE_CREDIT")));
        mvc.perform(get("/admin/approvals/{id}/effect", reversal).with(APPROVER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.before.balance.amount").value(0))
                .andExpect(jsonPath("$.after.balance.amount").value(2_000))
                .andExpect(jsonPath("$.dueDate").value(DUE.plusDays(8).toString()));
        decideAndRun(reversal);
        assertAmounts(id, 9_000, 7_000, 0);
        send(reversals, OPERATOR, "k2", body).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BALANCE_CHANGED"));

        decideAndRun(approvalId(send(charges, OPERATOR, "k3", body).andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("ADD_CHARGE"))));
        assertAmounts(id, 11_000, 7_000, 0);

        for (String path : List.of(reversals, charges)) {
            send(path, APPROVER, "k4", body).andExpect(status().isForbidden());
            send(path, OPERATOR, "k4", "{\"amount\": 1}").andExpect(status().isBadRequest());
            send(path, OPERATOR, "k4", "{\"reason\": \"사유\"}").andExpect(status().isBadRequest());
        }
    }

    @Test
    void 청구를_취소하고_재발행하고_관계를_조회한다() throws Exception {
        ReceivableId id = issued(10_000);
        InvoiceId original = effective(id);
        String replacement = """
                {"replacement": {"lines": [
                    {"type": "PLAN_FEE", "amount": 10000, "description": "월 요금"},
                    {"type": "FIXED_DISCOUNT", "amount": -1000, "description": "빠진 할인"}],
                  "dueDate": "2026-03-09"}, "reason": "할인 누락"}""";
        decideAndRun(approvalId(send("/admin/invoices/" + original + "/void", OPERATOR, "k1", replacement)));
        assertAmounts(id, 9_000, 0, 0);
        InvoiceId second = effective(id);
        mvc.perform(get("/invoices/{id}", second.value()).with(OPERATOR)).andExpect(status().isOk())
                .andExpect(jsonPath("$.invoice.replacesId.value").value(original.toString()))
                .andExpect(jsonPath("$.invoice.reason").value("할인 누락"));

        decideAndRun(approvalId(send("/admin/invoices/" + second + "/void", OPERATOR, "k2", "{\"reason\": \"계약 무효\"}")));
        assertAmounts(id, 0, 0, 0);
        decideAndRun(approvalId(send("/admin/invoices/" + second + "/reissue", OPERATOR, "k3", replacement)));
        assertAmounts(id, 9_000, 0, 0);
    }

    @Test
    void 권한이_없거나_내용이_빠졌거나_대상이_없으면_거부한다() throws Exception {
        ReceivableId id = issued(10_000);
        String path = "/admin/receivables/" + id + "/adjustments";
        String body = "{\"amount\": 3000, \"reason\": \"장애 보상\"}";
        for (String role : List.of("SUPPORT_READONLY", "COLLECTION_OPERATOR", "APPROVER")) {
            send(path, as("park", role), "k1", body).andExpect(status().isForbidden());
            send("/admin/invoices/" + UUID.randomUUID() + "/void", as("park", role), "k1", "{\"reason\": \"사유\"}")
                    .andExpect(status().isForbidden());
        }
        send(path, OPERATOR, "k2", "{\"reason\": \"장애 보상\"}").andExpect(status().isBadRequest());
        send(path, OPERATOR, "k2", "{\"amount\": 3000}").andExpect(status().isBadRequest());
        send("/admin/invoices/" + effective(id) + "/reissue", OPERATOR, "k2", "{\"reason\": \"사유\"}")
                .andExpect(status().isBadRequest());
        send("/admin/receivables/" + UUID.randomUUID() + "/adjustments", OPERATOR, "k2", body).andExpect(status().isNotFound());
        assertAmounts(id, 10_000, 0, 0);
    }

    private void decideAndRun(String approval) throws Exception {
        send("/admin/approvals/" + approval + "/approve", APPROVER, key(), "{\"reason\": \"확인\"}").andExpect(status().isOk());
        send("/admin/approvals/" + approval + "/execute", OPERATOR, key(), "{}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXECUTED"));
    }

    private ResultActions send(String path, RequestPostProcessor actor, String key, String body) throws Exception {
        return mvc.perform(post(path).with(actor).header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private String approvalId(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).at("/id/value").asString();
    }

    private static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }
}
