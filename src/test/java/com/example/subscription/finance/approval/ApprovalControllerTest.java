package com.example.subscription.finance.approval;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
class ApprovalControllerTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    JdbcClient jdbc;

    @Test
    void 거절한_결과를_목록에서_확인한다() throws Exception {
        UUID id = pendingApproval();
        mvc.perform(post("/admin/approvals/{id}/reject", id).with(as("lee", "APPROVER")).header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"근거 부족\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"));
        mvc.perform(get("/admin/approvals").param("status", "REJECTED").with(as("kim", "FINANCE_OPERATOR")))
                .andExpect(jsonPath("$[0].id.value").value(id.toString()))
                .andExpect(jsonPath("$[0].decisionReason").value("근거 부족"));
    }

    @Test
    void 요청_번호가_없거나_권한이_없거나_대상이_없으면_거부한다() throws Exception {
        UUID id = pendingApproval();
        mvc.perform(post("/admin/approvals/{id}/approve", id).with(as("lee", "APPROVER"))
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isBadRequest());
        mvc.perform(get("/admin/approvals").with(as("park", "SUPPORT_READONLY"))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/approvals/{id}", UUID.randomUUID()).with(as("lee", "APPROVER"))).andExpect(status().isNotFound());
    }

    private UUID pendingApproval() {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO approval_requests (id, type, customer_id, target_id, proposal, observed_state, reason, status,
                                               requested_by, requested_at)
                VALUES (?, 'CREDIT', ?, ?, '{}', 's', '사유', 'PENDING', 'kim', now())""")
                .params(id, UUID.randomUUID(), UUID.randomUUID()).update();
        return id;
    }

    private static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }
}
