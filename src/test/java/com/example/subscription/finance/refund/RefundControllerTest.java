package com.example.subscription.finance.refund;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
@Import(LedgerScenario.class)
class RefundControllerTest extends RefundFixture {

    private static final RequestPostProcessor OPERATOR = as("kim", "FINANCE_OPERATOR");
    private static final RequestPostProcessor APPROVER = as("lee", "APPROVER");
    private static final String REFUND = "{\"amount\": 3000, \"reason\": \"감액분 반환\"}";

    @Autowired
    MockMvc mvc;

    @Test
    @TlaInvariant({"R07.R07_04_ReturnedNotAllocated", "R07.R07_08_UnresolvedRefundReserved"})
    void UAT_11_R07_04_완납된_청구를_감액하고_환불해도_채권은_한_번만_준다() throws Exception {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId receipt = paid("pg-1", 10_000, receivable);
        String refundPath = "/admin/receipts/" + receipt + "/refunds";
        // 감액하기 전에는 모두 충당돼 있어 환불할 돈이 없다.
        send(refundPath, OPERATOR, "k0", REFUND).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BALANCE_CHANGED"));

        decideAndRun(send("/admin/receivables/" + receivable + "/adjustments", OPERATOR, "k1",
                "{\"amount\": 3000, \"reason\": \"장애 보상\"}"));
        assertReceivable(receivable, 7_000, 7_000);
        assertReceipt(receipt, 0, 7_000, 0);

        decideAndRun(send(refundPath, OPERATOR, "k2", REFUND).andExpect(jsonPath("$.type").value("REFUND")));
        assertReceipt(receipt, 0, 7_000, 3_000);
        provider.willRespond(Behavior.APPROVE_THEN_LOSE_RESPONSE);
        processor.sendRequested();
        mvc.perform(get("/admin/refunds").with(OPERATOR)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].status").value("UNKNOWN"))
                .andExpect(jsonPath("$[0].amount.amount").value(3_000));
        assertReceipt(receipt, 0, 7_000, 3_000);
        processor.checkUnresolved();

        assertReceipt(receipt, 3_000, 7_000, 0);
        assertReceivable(receivable, 7_000, 7_000);
        String refund = refunds.findByReceipt(receipt).getFirst().id().toString();
        mvc.perform(get("/admin/refunds").param("receiptId", receipt.toString()).with(OPERATOR))
                .andExpect(jsonPath("$[0].id.value").value(refund)).andExpect(jsonPath("$[0].status").value("SUCCEEDED"));
        mvc.perform(get("/admin/refunds/{id}", refund).with(APPROVER)).andExpect(status().isOk())
                .andExpect(jsonPath("$.reason").value("감액분 반환"));

        // 이어서 카드사가 남은 돈을 되찾아 가면 줄어든 금액까지만 되살아난다.
        chargeback("pg-1", "cb-1", 7_000);
        assertReceipt(receipt, 10_000, 0, 0);
        assertReceivable(receivable, 7_000, 0);
    }

    @Test
    void UAT_18_권한이_없는_사람은_환불을_요청하거나_스스로_승인할_수_없다() throws Exception {
        ReceiptId receipt = unallocated(10_000);
        String path = "/admin/receipts/" + receipt + "/refunds";
        for (String role : List.of("SUPPORT_READONLY", "COLLECTION_OPERATOR", "APPROVER")) {
            send(path, as("park", role), "k1", REFUND).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN")).andExpect(jsonPath("$.detail").isNotEmpty());
            send("/admin/receipts/" + UUID.randomUUID() + "/refunds", as("park", role), "k1", REFUND)
                    .andExpect(status().isForbidden());
        }
        RequestPostProcessor both = as("choi", "FINANCE_OPERATOR", "APPROVER");
        String approval = approvalId(send(path, both, "k2", REFUND).andExpect(status().isOk()));
        send("/admin/approvals/" + approval + "/approve", both, "k3", "{\"reason\": \"확인\"}").andExpect(status().isForbidden());
        send("/admin/approvals/" + approval + "/execute", both, "k4", "{}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("NOT_APPROVED"));
        mvc.perform(get("/admin/refunds").with(as("park", "CATALOG_OPERATOR"))).andExpect(status().isForbidden());
        processor.sendRequested();
        assertThat(provider.approvedCount()).isZero();
        assertReceipt(receipt, 0, 0, 0);
    }

    @Test
    void 내용이_빠졌거나_환불할_수_없는_수납이면_이유를_알려_거부한다() throws Exception {
        ReceiptId receipt = unallocated(10_000);
        String path = "/admin/receipts/" + receipt + "/refunds";
        send(path, OPERATOR, "k", "{\"reason\": \"사유\"}").andExpect(status().isBadRequest());
        send(path, OPERATOR, "k", "{\"amount\": 3000}").andExpect(status().isBadRequest());
        send("/admin/receipts/" + UUID.randomUUID() + "/refunds", OPERATOR, "k", REFUND).andExpect(status().isNotFound());
        send("/admin/receipts/" + data.receipt(null, Money.won(5_000)) + "/refunds", OPERATOR, "k", REFUND)
                .andExpect(status().isConflict());
        send("/admin/receipts/" + data.receipt(customer, Money.won(5_000)) + "/refunds", OPERATOR, "k", REFUND)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("카드로 결제한 수납만")));
    }

    private void decideAndRun(ResultActions requested) throws Exception {
        String approval = approvalId(requested.andExpect(status().isOk()));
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

    private static RequestPostProcessor as(String subject, String... roles) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(roles)));
    }
}
