package com.example.subscription.reporting.adapter.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
@Import(LedgerScenario.class)
class ReportingApiTest {

    private static final List<String> STAFF_PATHS = List.of("/admin/receivables", "/admin/reports/summary",
            "/admin/customers/" + UUID.randomUUID() + "/billing-summary");

    private final CustomerId customer = CustomerId.newId();
    private final CustomerId other = CustomerId.newId();

    @Autowired
    MockMvc mvc;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    JdbcClient jdbc;

    @Test
    void 고객은_자기_요약만_보고_다른_고객의_자료는_있는지도_알_수_없다() throws Exception {
        var mine = scenario.opened(customer, 10_000);
        var theirs = scenario.opened(other, 77_000);
        scenario.allocate(other, theirs, 5_000, null);
        jdbc.sql("INSERT INTO payment_methods VALUES (?, ?, 'fake', 'secret-token', '****-1234', 'ACTIVE', now())")
                .params(UUID.randomUUID(), customer.value()).update();
        jdbc.sql("""
                INSERT INTO receipts (id, customer_id, method, source, source_account, external_txn_id, payer_name, proof_ref,
                                      received_at, gross, operation_id, recorded_at)
                SELECT ?, ?, 'BANK_TRANSFER', 'secret-bank', 'secret-account', 'secret-txn', '홍길동', 'secret-proof', now(), 3000, id, now()
                FROM financial_operations LIMIT 1""").params(UUID.randomUUID(), customer.value()).update();

        // 다른 고객의 번호를 적어 보내도 쓰지 않는다.
        String body = mvc.perform(get("/me/billing-summary").param("customerId", other.toString()).with(self(customer)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.customerId").value(customer.toString()))
                .andExpect(jsonPath("$.subscriptions.length()").value(1))
                .andExpect(jsonPath("$.subscriptions[0].cycles[0].receivable.receivableId").value(mine.toString()))
                .andExpect(jsonPath("$.subscriptions[0].cycles[0].receivable.outstanding").value(10_000))
                .andExpect(jsonPath("$.totals.unallocated").value(3_000)).andExpect(jsonPath("$.paymentMethod").value("****-1234"))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain(other.toString(), theirs.toString(), "77000", "secret", "홍길동");

        for (String path : STAFF_PATHS) {
            mvc.perform(get(path).with(self(customer))).andExpect(status().isForbidden());
        }
        // 자료가 있는 고객과 없는 고객의 응답이 같다.
        mvc.perform(get("/admin/customers/{id}/billing-summary", other).with(self(customer))).andExpect(status().isForbidden());
    }

    @Test
    void 역할마다_볼_수_있는_조회가_다르다() throws Exception {
        for (String path : STAFF_PATHS) {
            for (String role : List.of("COLLECTION_OPERATOR", "FINANCE_OPERATOR", "APPROVER")) {
                mvc.perform(get(path).with(staff(role))).andExpect(status().isOk());
            }
            for (String role : List.of("CATALOG_OPERATOR", "SUBSCRIPTION_OPERATOR")) {
                mvc.perform(get(path).with(staff(role))).andExpect(status().isForbidden());
            }
            // 고객지원 담당자는 고객 한 명씩만 본다.
            mvc.perform(get(path).with(staff("SUPPORT_READONLY")))
                    .andExpect(path.contains("customers") ? status().isOk() : status().isForbidden());
        }
        mvc.perform(get("/me/billing-summary").with(staff("FINANCE_OPERATOR"))).andExpect(status().isForbidden());
        mvc.perform(get("/me/billing-summary")).andExpect(status().isUnauthorized());
    }

    @Test
    void 목록의_조건과_기준을_주소로_보낸다() throws Exception {
        var id = scenario.opened(customer, 10_000);
        scenario.opened(other, 7_000);
        mvc.perform(get("/admin/receivables").param("customerId", customer.toString()).param("state", "OPEN")
                        .param("dueFrom", "2026-03-09").param("dueTo", "2026-03-09").param("overdue", "false")
                        .param("cycleNumber", "1").param("asOfDate", "2026-03-02").param("knownAt", "2026-03-02T01:00:00Z")
                        .with(staff("COLLECTION_OPERATOR")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].receivableId").value(id.toString()))
                .andExpect(jsonPath("$.totals.outstanding").value(10_000)).andExpect(jsonPath("$.basis.asOfDate").value("2026-03-02"))
                .andExpect(jsonPath("$.basis.knownAt").value("2026-03-02T01:00:00Z"));
        String cursor = "2026-03-09_" + id;
        mvc.perform(get("/admin/receivables").param("customerId", customer.toString()).param("cursor", cursor)
                        .with(staff("COLLECTION_OPERATOR")))
                .andExpect(jsonPath("$.items.length()").value(0)).andExpect(jsonPath("$.totals.count").value(1));
        for (var wrong : List.of(List.of("state", "PAYED"), List.of("limit", "0"), List.of("limit", "201"), List.of("cursor", "x"),
                List.of("cursor", "2026-03-09_x"), List.of("asOfDate", "2026-03-03"), List.of("customerId", "x"))) {
            mvc.perform(get("/admin/receivables").param(wrong.get(0), wrong.get(1)).with(staff("COLLECTION_OPERATOR")))
                    .andExpect(status().isBadRequest());
        }
    }

    private static RequestPostProcessor self(CustomerId id) {
        return jwt().jwt(token -> token.subject("customer").claim("roles", List.of("CUSTOMER")).claim("customer_id", id.toString()));
    }

    private static RequestPostProcessor staff(String role) {
        return jwt().jwt(token -> token.subject("kim").claim("roles", List.of(role)));
    }
}
