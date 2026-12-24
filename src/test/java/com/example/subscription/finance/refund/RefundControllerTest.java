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
    }

    @Test
    void 송금_환불을_승인받아_실행하고_담당자가_결과를_등록한다() throws Exception {
        ReceiptId receipt = unallocatedDeposit(10_000);
        decideAndRun(send("/admin/receipts/" + receipt + "/refunds", OPERATOR, "k1", REFUND));
        decideAndRun(send("/admin/receipts/" + receipt + "/refunds", OPERATOR, "k2", REFUND));
        assertReceipt(receipt, 0, 0, 6_000);
        List<String> paths = refunds.findByReceipt(receipt).stream()
                .map(refund -> "/admin/refunds/" + refund.id() + "/manual-result").toList();
        String sent = "{\"transferTxnId\": \"t-1\", \"proofRef\": \"slip-1\", \"transferredAt\": \"2026-03-02T00:50:00Z\"}";

        for (String role : List.of("SUPPORT_READONLY", "COLLECTION_OPERATOR", "APPROVER")) {
            send(paths.getFirst(), as("park", role), "k3", sent).andExpect(status().isForbidden());
            send(paths.getFirst(), as("park", role), "k3", "{\"failureReason\": \"계좌 오류\"}").andExpect(status().isForbidden());
        }
        send(paths.getFirst(), OPERATOR, "k4", "{}").andExpect(status().isBadRequest());
        send(paths.getFirst(), OPERATOR, "k4", "{\"transferTxnId\": \"t-1\"}").andExpect(status().isBadRequest());
        send(paths.getFirst(), OPERATOR, "k4", sent.replace("}", ", \"failureReason\": \"계좌 오류\"}")).andExpect(status().isBadRequest());
        assertReceipt(receipt, 0, 0, 6_000);

        send(paths.getFirst(), OPERATOR, "k5", sent).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.providerTxnId").value("t-1")).andExpect(jsonPath("$.proofRef").value("slip-1"));
        send(paths.getLast(), OPERATOR, "k6", "{\"failureReason\": \"계좌 오류\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
        assertReceipt(receipt, 3_000, 0, 0);
    }

    @Test
    void 수납_취소를_요청하고_스스로_승인할_수_없으며_승인받아_실행한다() throws Exception {
        ReceivableId receivable = scenario.opened(customer, 10_000);
        ReceiptId receipt = deposited("txn", 10_000, receivable);
        String path = "/admin/receipts/" + receipt + "/reversal";
        String body = "{\"reason\": \"다른 회사의 입금\"}";
        for (String role : List.of("SUPPORT_READONLY", "COLLECTION_OPERATOR", "APPROVER")) {
            send(path, as("park", role), "k1", body).andExpect(status().isForbidden());
        }
        send(path, OPERATOR, "k1", "{}").andExpect(status().isBadRequest());
        send("/admin/receipts/" + data.receipt(null, Money.won(5_000)) + "/reversal", OPERATOR, "k1", body)
                .andExpect(status().isConflict());
        RequestPostProcessor both = as("choi", "FINANCE_OPERATOR", "APPROVER");
        String approval = approvalId(send(path, both, "k2", body).andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("REVERSE_RECEIPT")));
        send("/admin/approvals/" + approval + "/approve", both, "k3", "{\"reason\": \"확인\"}").andExpect(status().isForbidden());
        assertReceipt(receipt, 0, 10_000, 0);
        decideAndRun(send(path, OPERATOR, "k4", body));
        assertReceipt(receipt, 10_000, 0, 0);
        assertReceivable(receivable, 10_000, 0);

        send("/admin/receipts", as("park", "COLLECTION_OPERATOR"), "k5", """
                {"method": "BANK_TRANSFER", "source": "bank", "sourceAccount": "account-1", "externalTxnId": "txn",
                 "proofRef": "proof-1", "receivedAt": "2026-03-02T00:30:00Z", "amount": 10000, "reason": "고객 정정",
                 "replacesReceiptId": "%s"}""".formatted(receipt)).andExpect(status().isOk())
                .andExpect(jsonPath("$.replaces.value").value(receipt.toString()))
                .andExpect(jsonPath("$.cancelled").value(false));
    }

    @Test
    void 반영하지_못한_차지백의_처리를_요청하고_스스로_승인할_수_없으며_승인받아_실행한다() throws Exception {
        ReceiptId receipt = unallocated(10_000);
        chargeback(receipts.get(receipt).externalTxnId(), "cb-1", 10_001);
        String path = "/admin/receipts/" + receipt + "/held-returns/cb-1/resolution";
        String release = "{\"resolution\": \"RELEASE\", \"reason\": \"결제사 확인\"}";
        send(path, as("park", "COLLECTION_OPERATOR"), "k1", release).andExpect(status().isForbidden());
        send(path, OPERATOR, "k1", "{\"reason\": \"결제사 확인\"}").andExpect(status().isBadRequest());
        send(path.replace("cb-1", "cb-2"), OPERATOR, "k1", release).andExpect(status().isNotFound());
        send(path, OPERATOR, "k1", release.replace("RELEASE", "REFLECT")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BALANCE_CHANGED"));
        RequestPostProcessor both = as("choi", "FINANCE_OPERATOR", "APPROVER");
        String approval = approvalId(send(path, both, "k2", release).andExpect(status().isOk()));
        send("/admin/approvals/" + approval + "/approve", both, "k3", "{\"reason\": \"확인\"}").andExpect(status().isForbidden());
        assertThat(refunds.sendBlocked(receipt)).isTrue();
        decideAndRun(send(path, OPERATOR, "k4", release));
        assertThat(refunds.sendBlocked(receipt)).isFalse();
        assertReceipt(receipt, 0, 0, 0);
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
