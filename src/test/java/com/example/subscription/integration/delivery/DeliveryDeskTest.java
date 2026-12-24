package com.example.subscription.integration.delivery;

import static com.example.subscription.receivables.LedgerScenario.is;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.integration.BusinessResults;
import com.example.subscription.integration.IntegrationFakes;
import com.example.subscription.integration.IntegrationFakes.FakeExternalSystem;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

@IntegrationTest
@AutoConfigureMockMvc
@Import({IntegrationFakes.class, BusinessResults.class, LedgerScenario.class})
class DeliveryDeskTest {

    private static final Actor KIM = BusinessResults.KIM;

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    DeliveryDesk desk;
    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    FakeExternalSystem external;
    @Autowired
    BusinessResults results;
    @Autowired
    LedgerScenario ledger;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MockMvc mvc;

    @Test
    @TlaInvariant("R06.R06_04_EventuallyDelivered")
    void R06_04_담당자가_다시_보내게_하면_같은_이벤트_번호로_전달되고_횟수는_새로_센다() {
        EventId event = dead(customer);
        Delivery again = desk.sendAgain(event, Destination.EXTERNAL_SYSTEM, "수신 시스템 복구", "k", KIM);
        assertThat(again.status()).isEqualTo(DeliveryStatus.PENDING);
        assertThat(again.attempts()).isZero();

        dispatcher.sendToExternalSystem();
        assertThat(external.receivedIds()).containsExactly(event);
        assertThat(desk.findByStatus(DeliveryStatus.DEAD, KIM)).isEmpty();
        assertThat(jdbc.sql("""
                SELECT a.actor_id || ':' || a.reason || ':' || (a.before_value ->> 'status') || ':' || (a.after_value ->> 'status')
                       || ':' || o.type || ':' || (o.customer_id = ?)
                FROM audit_logs a JOIN financial_operations o ON o.id = a.operation_id WHERE a.action = 'DELIVERY_SENT_AGAIN'""")
                .param(customer.value()).query(String.class).single())
                .isEqualTo("kim:수신 시스템 복구:DEAD:PENDING:HANDLE_DELIVERY:true");
    }

    @Test
    @TlaInvariant({"R06.R06_05_StaysListed", "R06.R06_05_FailureKeepsAmount"})
    void R06_05_보내지_않고_끝내면_처리자와_사유가_남고_금액은_그대로다() {
        ReceivableId receivable = ledger.opened(customer, 10_000);
        dispatcher.sendToExternalSystem();
        external.reset();
        String amounts = results.amounts();
        EventId event = dead(customer);

        Delivery closed = desk.close(event, Destination.EXTERNAL_SYSTEM, "전화로 알림", "k", KIM);

        assertThat(closed.status()).isEqualTo(DeliveryStatus.HANDLED);
        assertThat(closed.handledBy()).isEqualTo("kim");
        assertThat(closed.handledReason()).isEqualTo("전화로 알림");
        clock.advance(Duration.ofDays(1));
        dispatcher.sendToExternalSystem();
        assertThat(external.received).isEmpty();
        assertThat(results.amounts()).isEqualTo(amounts).contains(receivable.toString());
    }

    @Test
    void 고객이_없는_거래의_전달도_처리한다() {
        EventId event = dead(null);
        assertThat(desk.close(event, Destination.EXTERNAL_SYSTEM, "확인", "k", KIM).status()).isEqualTo(DeliveryStatus.HANDLED);
    }

    @Test
    void 같은_요청을_다시_보내면_이전_결과를_받고_이미_처리한_건은_거부한다() {
        EventId event = dead(customer);
        Delivery first = desk.sendAgain(event, Destination.EXTERNAL_SYSTEM, "복구", "k", KIM);
        assertThat(desk.sendAgain(event, Destination.EXTERNAL_SYSTEM, "복구", "k", KIM)).isEqualTo(first);
        assertThatThrownBy(() -> desk.close(event, Destination.EXTERNAL_SYSTEM, "복구", "k", KIM))
                .satisfies(is(ErrorCode.IDEMPOTENCY_CONFLICT));
        assertThatThrownBy(() -> desk.close(event, Destination.EXTERNAL_SYSTEM, "복구", "k2", KIM))
                .satisfies(is(ErrorCode.INVALID_STATE));
    }

    @Test
    void 권한이나_사유나_대상이_없으면_거부한다() {
        EventId event = dead(customer);
        var support = new Actor("park", Set.of(Role.SUPPORT_READONLY), null);
        assertThat(desk.findByStatus(DeliveryStatus.DEAD, support)).hasSize(1);
        assertThatThrownBy(() -> desk.close(event, Destination.EXTERNAL_SYSTEM, "사유", "a", support)).satisfies(is(ErrorCode.FORBIDDEN));
        assertThatThrownBy(() -> desk.close(event, Destination.EXTERNAL_SYSTEM, " ", "b", KIM)).satisfies(is(ErrorCode.INVALID_REQUEST));
        assertThatThrownBy(() -> desk.close(event, Destination.CUSTOMER_NOTIFICATION, "사유", "c", KIM)).satisfies(is(ErrorCode.NOT_FOUND));
        var me = new Actor("me", Set.of(Role.CUSTOMER), customer);
        assertThatThrownBy(() -> desk.findByStatus(DeliveryStatus.DEAD, me)).satisfies(is(ErrorCode.FORBIDDEN));
    }

    @Test
    void API로_목록을_보고_처리한다() throws Exception {
        EventId event = dead(customer);
        UUID aggregate = desk.findByStatus(DeliveryStatus.DEAD, KIM).getFirst().aggregateId();
        mvc.perform(get("/admin/deliveries").with(as("COLLECTION_OPERATOR"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].eventId.value").value(event.toString()))
                .andExpect(jsonPath("$[0].lastError").value("응답 없음"));
        mvc.perform(post("/admin/deliveries/{id}/EXTERNAL_SYSTEM/send-again", event).with(as("COLLECTION_OPERATOR"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"복구\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/admin/deliveries/{id}/EXTERNAL_SYSTEM/send-again", event).with(as("COLLECTION_OPERATOR"))
                        .header("Idempotency-Key", "k").contentType(MediaType.APPLICATION_JSON).content("{\"reason\": \"복구\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        dispatcher.sendToExternalSystem();
        mvc.perform(get("/admin/deliveries").param("aggregateId", aggregate.toString()).with(as("COLLECTION_OPERATOR")))
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].status").value("ACKED"));
        mvc.perform(get("/admin/deliveries").with(as("CATALOG_OPERATOR"))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/deliveries")).andExpect(status().isUnauthorized());
    }

    /** 다섯 번 실패해 담당자 목록에 오른 전달. */
    private EventId dead(CustomerId owner) {
        EventId event = results.publish(owner, EventType.RECEIPT_RECORDED, Map.of("amountMinor", 3_000));
        external.beforeReceive = received -> {
            throw new DeliveryFailedException("응답 없음");
        };
        for (int i = 0; i < OutboxDispatcher.MAX_TRIES; i++) {
            dispatcher.sendToExternalSystem();
            clock.advance(Duration.ofHours(6));
        }
        external.reset();
        assertThat(desk.findByStatus(DeliveryStatus.DEAD, KIM)).extracting(Delivery::eventId).containsExactly(event);
        return event;
    }

    private static RequestPostProcessor as(String role) {
        return jwt().jwt(token -> token.subject("kim").claim("roles", List.of(role)));
    }
}
