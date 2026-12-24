package com.example.subscription.finance.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
@Import(LedgerScenario.class)
class SettlementControllerTest extends SettlementFixture {

    @Autowired
    MockMvc mvc;
    @Autowired
    MutableClock clock;

    @Test
    void 대상을_정하지_않은_입금은_기한이_오래된_채권부터_제안만_하고_이의_제기를_표시한다() throws Exception {
        ReceivableId first = scenario.opened(customer, 1_000);
        // 처음 채권의 기한은 3월 9일이고 다음 회차는 한 달 뒤다.
        ReceivableId late = nextCycle(first, 3, 4_000);
        ReceivableId middle = nextCycle(first, 2, 3_000);
        scenario.opened(CustomerId.newId(), 9_000);
        clock.moveTo(LocalDate.of(2026, 3, 10));
        ReceiptId receipt = data.receipt(customer, Money.won(5_000));
        send("/admin/receivables/{id}/dispute", middle.value(), "d1", "{\"reason\": \"금액 이의\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.disputed").value(true)).andExpect(jsonPath("$.balance.amount").value(3_000));

        suggestion(receipt, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.lines.length()").value(3))
                .andExpect(jsonPath("$.lines[0].receivableId.value").value(first.toString()))
                .andExpect(jsonPath("$.lines[0].overdue").value(true))
                .andExpect(jsonPath("$.lines[0].amount.amount").value(1_000))
                .andExpect(jsonPath("$.lines[1].receivableId.value").value(middle.toString()))
                .andExpect(jsonPath("$.lines[1].disputed").value(true))
                .andExpect(jsonPath("$.lines[1].overdue").value(false))
                .andExpect(jsonPath("$.lines[1].amount.amount").value(3_000))
                .andExpect(jsonPath("$.lines[2].amount.amount").value(1_000))
                .andExpect(jsonPath("$.remaining.amount").value(0));
        suggestion(receipt, middle).andExpect(jsonPath("$.lines.length()").value(2))
                .andExpect(jsonPath("$.lines[1].receivableId.value").value(late.toString()))
                .andExpect(jsonPath("$.lines[1].amount.amount").value(4_000));
        assertThat(count("allocations")).isZero();

        suggestion(data.receipt(null, Money.won(1)), null).andExpect(status().isConflict());
        mvc.perform(get("/admin/receipts/{id}/allocation-suggestion", receipt.value()).with(as("lee", "SUPPORT_READONLY")))
                .andExpect(status().isForbidden());
    }

    @Test
    void 입금을_바로_충당하고_취소하고_다시_충당한다() throws Exception {
        ReceivableId a = scenario.opened(customer, 2_000);
        ReceivableId b = scenario.opened(customer, 5_000);
        String deposit = """
                {"customerId": "%s", "method": "BANK_TRANSFER", "source": "bank", "sourceAccount": "account-1",
                 "externalTxnId": "txn", "proofRef": "proof-1", "receivedAt": "2026-02-27T03:00:00Z", "amount": 3000,
                 "receivableIds": ["%s"], "reason": "입금 확인"}""".formatted(customer, a);
        String body = post("/admin/deposits", "k1", deposit).andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(true)).andExpect(jsonPath("$.state.available.amount").value(1_000))
                .andReturn().getResponse().getContentAsString();
        post("/admin/deposits", "k2", deposit).andExpect(jsonPath("$.created").value(false));
        // 받은 돈은 입금일에, 충당은 채권이 생긴 날에 넣는다(Q50).
        assertThat(jdbc.sql("SELECT kind || ' ' || occurred_on FROM receipt_movements ORDER BY seq").query(String.class).list())
                .containsExactly("RECEIVE 2026-02-27", "ALLOCATE 2026-03-02");

        UUID allocation = UUID.fromString(JsonPath.read(body, "$.state.allocations[0].id.value"));
        UUID receipt = UUID.fromString(JsonPath.read(body, "$.state.receipt.id.value"));
        send("/admin/allocations/{id}/reverse", allocation, "k3", "{}").andExpect(status().isBadRequest());
        send("/admin/allocations/{id}/reverse", allocation, "k3", "{\"amount\": 500, \"reason\": \"잘못 충당\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.available.amount").value(1_500));
        send("/admin/allocations/{id}/reverse", allocation, "k4", "{\"reason\": \"잘못 충당\"}")
                .andExpect(jsonPath("$.available.amount").value(3_000));

        String request = "{\"allocations\": [{\"receivableId\": \"%s\", \"amount\": %d}], \"reason\": \"재충당\"}";
        send("/admin/receipts/{id}/allocations", receipt, "k5", request.formatted(b, 3_001)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BALANCE_CHANGED"));
        send("/admin/receipts/{id}/allocations", receipt, "k5", request.formatted(b, 3_000)).andExpect(status().isOk())
                .andExpect(jsonPath("$.allocations.length()").value(4)).andExpect(jsonPath("$.available.amount").value(0));
        assertThat(balance(a)).isEqualTo(2_000);
        assertThat(balance(b)).isEqualTo(2_000);
        assertConsistent();
    }

    @Test
    void 필요한_값이나_요청_번호가_없으면_거부한다() throws Exception {
        ReceivableId id = scenario.opened(customer, 2_000);
        ReceiptId receipt = data.receipt(customer, Money.won(2_000));
        post("/admin/deposits", "k", "{}").andExpect(status().isBadRequest());
        send("/admin/receipts/{id}/allocations", receipt.value(), "k", "{\"reason\": \"사유\"}").andExpect(status().isBadRequest());
        send("/admin/receipts/{id}/allocations", receipt.value(), "k", "{\"allocations\": [null], \"reason\": \"사유\"}")
                .andExpect(status().isBadRequest());
        send("/admin/receivables/{id}/dispute", id.value(), "k", "{}").andExpect(status().isBadRequest());
        send("/admin/receivables/{id}/dispute/resolve", id.value(), "k", "{\"reason\": \"사유\"}").andExpect(status().isConflict());
        send("/admin/allocations/{id}/reverse", UUID.randomUUID(), "k", "{\"reason\": \"사유\"}").andExpect(status().isNotFound());
        mvc.perform(MockMvcRequestBuilders
                .post("/admin/receivables/{id}/dispute", id.value()).with(as("kim", "COLLECTION_OPERATOR"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"사유\"}")).andExpect(status().isBadRequest());
    }

    private ResultActions suggestion(ReceiptId receipt, ReceivableId excluded) throws Exception {
        var request = get("/admin/receipts/{id}/allocation-suggestion", receipt.value()).with(as("kim", "COLLECTION_OPERATOR"));
        return mvc.perform(excluded == null ? request : request.param("exclude", excluded.toString()));
    }

    private ResultActions post(String path, String key, String body) throws Exception {
        return send(path, null, key, body);
    }

    private ResultActions send(String path, UUID id, String key, String body) throws Exception {
        Object[] variables = id == null ? new Object[0] : new Object[] {id};
        return mvc.perform(MockMvcRequestBuilders.post(path, variables)
                .with(as("kim", "COLLECTION_OPERATOR")).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }
}
