package com.example.subscription.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Set;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.common.security.Role;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@IntegrationTest
@AutoConfigureMockMvc
@Import(SecurityTest.ProbeController.class)
class SecurityTest {

    @Autowired
    MockMvc mvc;

    @Test
    void 로그인하지_않으면_거부한다() throws Exception {
        mvc.perform(get("/test/actor")).andExpect(status().isUnauthorized());
    }

    @Test
    void 토큰에서_처리자를_얻는다() throws Exception {
        mvc.perform(get("/test/actor").with(jwt().jwt(token -> token.subject("kim").claim("roles", List.of("APPROVER")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("kim"))
                .andExpect(jsonPath("$.roles[0]").value("APPROVER"));
    }

    @Test
    void 토큰으로_작업_프로세스를_흉내_낼_수_없다() throws Exception {
        mvc.perform(get("/test/actor").with(jwt().jwt(token -> token.subject("kim").claim("roles", List.of("SYSTEM")))))
                .andExpect(status().isForbidden());
        mvc.perform(get("/test/actor").with(jwt().jwt(token -> token.subject("system:issuance"))))
                .andExpect(status().isForbidden());
    }

    @Test
    void 업무_오류는_코드와_함께_응답한다() throws Exception {
        mvc.perform(get("/test/error").with(jwt()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BALANCE_CHANGED"));
    }

    @Test
    void 고객은_다른_고객의_자료에_접근할_수_없다() {
        var me = CustomerId.newId();
        var customer = new Actor("me", Set.of(Role.CUSTOMER), me);
        customer.requireAccessTo(me);
        assertThatThrownBy(() -> customer.requireAccessTo(CustomerId.newId()))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThatThrownBy(() -> new Actor("nobody", Set.of(), null).requireAccessTo(me)).isInstanceOf(BusinessException.class);
    }

    @RestController
    static class ProbeController {

        private final CurrentActor currentActor;

        ProbeController(CurrentActor currentActor) {
            this.currentActor = currentActor;
        }

        @GetMapping("/test/actor")
        Actor actor() {
            return currentActor.get();
        }

        @GetMapping("/test/error")
        void error() {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "잔액이 모자란다");
        }
    }
}
