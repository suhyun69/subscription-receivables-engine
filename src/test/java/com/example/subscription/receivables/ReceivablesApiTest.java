package com.example.subscription.receivables;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
@Import(LedgerScenario.class)
class ReceivablesApiTest {

    @Autowired
    MockMvc mvc;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    MutableClock clock;

    @Test
    void UAT_14_기준일의_종류별_금액과_거래_내역을_조회한다() throws Exception {
        var customer = CustomerId.newId();
        var id = scenario.opened(customer, 10_000);
        clock.moveTo(LocalDate.of(2026, 3, 5));
        scenario.principal(customer, id, MovementKind.ADD_CHARGE, 1_000, null);
        scenario.principal(customer, id, MovementKind.CREDIT, 3_000, null);
        scenario.allocate(customer, id, 5_000, LocalDate.of(2026, 3, 3));
        scenario.writeOff(customer, id, 500);

        mvc.perform(get("/admin/receivables/{id}/balance", id).with(as("kim", "FINANCE_OPERATOR")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.original").value(10_000)).andExpect(jsonPath("$.added").value(1_000))
                .andExpect(jsonPath("$.reduced").value(3_000)).andExpect(jsonPath("$.allocated").value(5_000))
                .andExpect(jsonPath("$.writtenOff").value(500)).andExpect(jsonPath("$.balance").value(2_500));
        mvc.perform(get("/admin/receivables/{id}/balance", id).param("asOfDate", "2026-03-03").with(as("kim", "FINANCE_OPERATOR")))
                .andExpect(jsonPath("$.balance").value(5_000));
        mvc.perform(get("/admin/receivables/{id}/movements", id).param("asOfDate", "2026-03-03").with(as("kim", "FINANCE_OPERATOR")))
                .andExpect(jsonPath("$.length()").value(2)).andExpect(jsonPath("$[1].kind").value("ALLOCATE"));
        // 3일이 끝날 때 알고 있던 것은 최초 발생뿐이다.
        mvc.perform(get("/admin/receivables/{id}/movements", id).param("asOfDate", "2026-03-03")
                        .param("knownAt", "2026-03-03T14:59:59.999999Z").with(as("kim", "FINANCE_OPERATOR")))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void 고객은_운영_조회를_쓸_수_없고_없는_채권은_찾을_수_없다() throws Exception {
        mvc.perform(get("/admin/receivables/{id}/balance", UUID.randomUUID()).with(as("park", "SUBSCRIPTION_OPERATOR")))
                .andExpect(status().isForbidden());
        for (String path : List.of("balance", "movements")) {
            mvc.perform(get("/admin/receivables/{id}/" + path, UUID.randomUUID()).with(as("kim", "FINANCE_OPERATOR")))
                    .andExpect(status().isNotFound());
        }
    }

    @Test
    void 달을_마감하고_내역을_확인한다() throws Exception {
        mvc.perform(post("/admin/close-periods").with(as("kim", "FINANCE_OPERATOR")).header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"month\": \"2026-02\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.periodEnd").value("2026-02-28"));
        mvc.perform(get("/admin/close-periods").with(as("lee", "APPROVER")))
                .andExpect(jsonPath("$[0].closedBy").value("kim"));
        mvc.perform(post("/admin/close-periods").with(as("kim", "FINANCE_OPERATOR")).header("Idempotency-Key", "k2")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/admin/close-periods").with(as("park", "COLLECTION_OPERATOR")).header("Idempotency-Key", "k3")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"month\": \"2026-01\"}"))
                .andExpect(status().isForbidden());
    }

    private static RequestPostProcessor as(String subject, String role) {
        return jwt().jwt(token -> token.subject(subject).claim("roles", List.of(role)));
    }
}
