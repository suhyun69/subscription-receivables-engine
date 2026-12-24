package com.example.subscription.integration.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.integration.BusinessResults;
import com.example.subscription.integration.IntegrationFakes;
import com.example.subscription.integration.IntegrationFakes.FakeNotificationSender;
import com.example.subscription.integration.IntegrationFakes.ProcessDied;
import com.example.subscription.integration.delivery.DeliveryFailedException;
import com.example.subscription.integration.delivery.OutboxDispatcher;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

@IntegrationTest
@AutoConfigureMockMvc
@Import({IntegrationFakes.class, BusinessResults.class})
class CustomerNotificationTest {

    private final CustomerId customer = CustomerId.newId();

    @Autowired
    OutboxDispatcher dispatcher;
    @Autowired
    FakeNotificationSender sender;
    @Autowired
    NotificationLog log;
    @Autowired
    BusinessResults results;
    @Autowired
    BusinessTime time;
    @Autowired
    MutableClock clock;
    @Autowired
    MockMvc mvc;

    @Test
    void R06_06_보낸_안내마다_내용과_시점이_남는다() {
        EventId event = results.publish(customer, EventType.INVOICE_ISSUED,
                Map.of("documentNo", "INV-1", "kind", "ORIGINAL", "amountMinor", 10_000));
        clock.advance(Duration.ofMinutes(3));
        dispatcher.notifyCustomers();

        assertThat(sender.sent).hasSize(1);
        assertThat(log.findByCustomer(customer)).containsExactly(new SentNotice(event, customer, "TEST", "v1",
                sender.sent.getFirst().content(), time.now()));
        assertThat(sender.sent.getFirst().content()).isEqualTo("청구서가 발행되었습니다. 문서 번호: INV-1. 청구 금액: 10,000원.");
    }

    @Test
    void R06_06_보내지_못한_안내는_보낸_것으로_남지_않는다() {
        results.publish(customer, EventType.PAYMENT_FAILED, Map.of("amountMinor", 10_000));
        sender.beforeSend = () -> {
            throw new DeliveryFailedException("발송 거부");
        };
        dispatcher.notifyCustomers();
        assertThat(log.findByCustomer(customer)).isEmpty();
    }

    @Test
    void R06_06_보낸_직후_죽어도_다시_보낸_뒤_한_번_기록된다() {
        EventId event = results.publish(customer, EventType.PAYMENT_FAILED, Map.of("amountMinor", 10_000));
        sender.afterSend = () -> {
            throw new ProcessDied();
        };
        assertThatThrownBy(dispatcher::notifyCustomers).isInstanceOf(ProcessDied.class);
        sender.afterSend = () -> {
        };
        clock.advance(Duration.ofMinutes(5));
        dispatcher.notifyCustomers();

        assertThat(sender.sent).hasSize(2).containsOnly(sender.sent.getFirst());
        assertThat(log.findByCustomer(customer)).extracting(SentNotice::eventId).containsExactly(event);
    }

    /** 먼저 보낸 프로세스가 응답을 기다리는 동안 임대가 끝나 다른 프로세스도 보냈다. */
    @Test
    void R06_06_두_프로세스가_모두_보냈으면_기록은_하나다() {
        results.publish(customer, EventType.PAYMENT_SUCCEEDED, Map.of("amountMinor", 10_000));
        Instant start = time.now();
        sender.afterSend = () -> {
            sender.afterSend = () -> {
            };
            clock.advance(Duration.ofMinutes(5));
            dispatcher.notifyCustomers();
        };
        dispatcher.notifyCustomers();
        assertThat(sender.sent).hasSize(2);
        assertThat(log.findByCustomer(customer)).singleElement().satisfies(sent -> assertThat(sent.sentAt()).isAfter(start));
    }

    @Test
    void 고객에게_알리는_모든_결과에_안내_문구가_있다() {
        List<EventType> notified = Arrays.stream(EventType.values()).filter(EventType::notifiesCustomer).toList();
        notified.forEach(type -> results.publish(customer, type, Map.of()));
        results.publish(customer, EventType.RECEIPT_RECORDED, Map.of("amountMinor", 1_000));
        dispatcher.notifyCustomers();
        assertThat(sender.sent).hasSize(notified.size()).allSatisfy(notice -> assertThat(notice.content()).isNotBlank());
    }

    @Test
    void 결제_실패_안내에는_납부하거나_결제수단을_바꾸는_방법이_있다() {
        assertThat(content(EventType.PAYMENT_FAILED, Map.of("amountMinor", 10_000)))
                .isEqualTo("결제가 승인되지 않았습니다. 결제 요청 금액: 10,000원. 결제수단을 변경하거나 직접 납부해 주세요.");
    }

    @Test
    void 상각이나_취소로_끝난_채권을_납부됐다고_알리지_않는다() {
        assertThat(content(EventType.RECEIVABLE_SETTLED, Map.of("closureReason", "PAID"))).contains("모두 납부");
        assertThat(content(EventType.RECEIVABLE_SETTLED, Map.of("closureReason", "CLOSED_WRITTEN_OFF", "amountMinor", 10_000)))
                .doesNotContain("납부").doesNotContain("상각").doesNotContain("10,000");
    }

    @Test
    void 고객은_본인이_받은_안내만_본다() throws Exception {
        results.publish(customer, EventType.INVOICE_ISSUED, Map.of("amountMinor", 10_000));
        dispatcher.notifyCustomers();
        String path = "/customers/{id}/notifications";
        mvc.perform(get(path, customer).with(jwt().jwt(token -> token.subject("me").claim("roles", List.of("CUSTOMER"))
                        .claim("customer_id", customer.toString()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].content").value("청구서가 발행되었습니다. 청구 금액: 10,000원."))
                .andExpect(jsonPath("$[0].sentAt").exists());
        mvc.perform(get(path, customer).with(jwt().jwt(token -> token.subject("other").claim("roles", List.of("CUSTOMER"))
                .claim("customer_id", CustomerId.newId().toString())))).andExpect(status().isNotFound());
        mvc.perform(get(path, customer)).andExpect(status().isUnauthorized());
    }

    private String content(EventType type, Map<String, Object> payload) {
        results.publish(customer, type, payload);
        dispatcher.notifyCustomers();
        return sender.sent.getLast().content();
    }
}
