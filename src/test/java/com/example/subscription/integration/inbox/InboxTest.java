package com.example.subscription.integration.inbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import com.example.subscription.integration.IntegrationFakes;
import com.example.subscription.integration.IntegrationFakes.FakeInboxHandler;
import com.example.subscription.integration.IntegrationFakes.FakeWebhookVerifier;
import com.example.subscription.integration.IntegrationFakes.ProcessDied;
import com.example.subscription.integration.application.port.InboxHandler.Outcome;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.integration.inbox.Inbox.Received;
import com.example.subscription.integration.inbox.WebhookVerifier.VerifiedMessage;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@IntegrationTest
@AutoConfigureMockMvc
@Import(IntegrationFakes.class)
class InboxTest {

    private static final String PAID = "{\"id\": \"evt-1\", \"type\": \"payment\", \"amount\": 10000}";

    @Autowired
    Inbox inbox;
    @Autowired
    FakeWebhookVerifier verifier;
    @Autowired
    FakeInboxHandler handler;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    JsonMapper json;
    @Autowired
    MockMvc mvc;

    @Test
    void 서명을_확인한_웹훅을_저장하고_맡은_모듈이_한_번_처리한다() throws Exception {
        webhook(PAID).andExpect(status().isOk());
        assertThat(handler.handled).isEmpty();
        assertThat(only().status()).isEqualTo(InboxStatus.RECEIVED);

        inbox.processReceived();
        inbox.processReceived();

        assertThat(handler.handled).singleElement().satisfies(message -> {
            assertThat(message.source()).isEqualTo("test-pg");
            assertThat(message.eventId()).isEqualTo("evt-1");
            assertThat(message.payload().get("amount").longValue()).isEqualTo(10_000);
            assertThat(message.receivedAt()).isEqualTo(clock.instant());
        });
        assertThat(only().status()).isEqualTo(InboxStatus.PROCESSED);
    }

    @Test
    void 서명을_확인할_수_없으면_저장하지_않고_거부한다() throws Exception {
        String signature = verifier.sign(PAID.getBytes(StandardCharsets.UTF_8));
        mvc.perform(post("/webhooks/pg/test-pg").content(PAID)).andExpect(status().isForbidden());
        mvc.perform(post("/webhooks/pg/test-pg").content(PAID.replace("10000", "1")).header(FakeWebhookVerifier.SIGNATURE, signature))
                .andExpect(status().isForbidden());
        mvc.perform(post("/webhooks/pg/unknown").content(PAID).header(FakeWebhookVerifier.SIGNATURE, signature))
                .andExpect(status().isForbidden());
        mvc.perform(post("/webhooks/pg/test-pg").content(new byte[WebhookController.MAX_BODY_BYTES + 1]))
                .andExpect(status().isBadRequest());
        assertThat(count()).isZero();
    }

    @Test
    void 반복해서_온_웹훅은_한_번만_저장하고_성공으로_응답한다() throws Exception {
        webhook(PAID).andExpect(status().isOk());
        inbox.processReceived();
        // 키의 순서와 공백이 달라도 같은 내용이다.
        webhook("{\"amount\":10000,\"type\":\"payment\",\"id\":\"evt-1\"}").andExpect(status().isOk());
        inbox.processReceived();
        assertThat(count()).isEqualTo(1);
        assertThat(handler.handled).hasSize(1);
        assertThat(only().status()).isEqualTo(InboxStatus.PROCESSED);
    }

    @Test
    void 동시에_온_같은_웹훅은_하나만_저장된다() {
        var received = IntStream.range(0, 8).mapToObj(i -> CompletableFuture.supplyAsync(() -> receive(PAID)))
                .toList().stream().map(CompletableFuture::join).toList();
        assertThat(received).containsOnlyOnce(Received.NEW).contains(Received.REPEATED).doesNotContain(Received.CONFLICTING);
        assertThat(count()).isEqualTo(1);
    }

    @Test
    void 처리하기_전에_같은_번호로_다른_내용이_오면_처리하지_않고_사람이_본다() throws Exception {
        webhook(PAID).andExpect(status().isOk());
        webhook(PAID.replace("10000", "1")).andExpect(status().isOk());
        inbox.processReceived();
        assertThat(handler.handled).isEmpty();
        assertThat(only().status()).isEqualTo(InboxStatus.NEEDS_REVIEW);
        assertThat(only().lastError()).startsWith("같은 번호로 다른 내용이 왔다");
        assertThat(jdbc.sql("SELECT payload ->> 'amount' FROM inbox_events").query(String.class).single()).isEqualTo("10000");
    }

    @Test
    void 처리한_뒤나_처리하는_동안_다른_내용이_와도_사람이_본다() {
        receive(PAID);
        handler.behavior = message -> {
            CompletableFuture.runAsync(() -> receive(PAID.replace("10000", "1"))).orTimeout(10, TimeUnit.SECONDS).join();
            return Outcome.PROCESSED;
        };
        inbox.processReceived();
        assertThat(only().status()).isEqualTo(InboxStatus.NEEDS_REVIEW);

        handler.reset();
        String second = PAID.replace("evt-1", "evt-2");
        receive(second);
        inbox.processReceived();
        assertThat(receive(second.replace("10000", "1"))).isEqualTo(Received.CONFLICTING);
        assertThat(inbox.findByStatus(InboxStatus.NEEDS_REVIEW)).extracting(InboxEntry::eventId).containsExactly("evt-1", "evt-2");
    }

    /** 결과가 요청보다 먼저 온 것처럼 맡은 모듈이 아직 처리할 수 없으면 나중에 다시 부른다. */
    @Test
    void 처리하지_못한_메시지는_뒤의_메시지를_막지_않고_간격을_늘려_다시_처리한다() {
        receive(PAID);
        clock.advance(Duration.ofSeconds(1));
        receive(PAID.replace("evt-1", "evt-2"));
        handler.behavior = message -> {
            if (message.eventId().equals("evt-1")) {
                throw new IllegalStateException("card=1234");
            }
            return Outcome.PROCESSED;
        };
        inbox.processReceived();
        assertThat(handledIds()).containsExactly("evt-1", "evt-2");
        InboxEntry failed = inbox.findByStatus(InboxStatus.RECEIVED).getFirst();
        assertThat(failed.attempts()).isEqualTo(1);
        assertThat(failed.lastError()).contains("IllegalStateException").doesNotContain("1234");

        inbox.processReceived();
        assertThat(handledIds()).hasSize(2);
        clock.advance(Duration.ofMinutes(1));
        inbox.processReceived();
        assertThat(handledIds()).hasSize(3);
        clock.advance(Duration.ofMinutes(1));
        inbox.processReceived();
        assertThat(handledIds()).hasSize(3);
        clock.advance(Duration.ofMinutes(1));
        handler.behavior = message -> Outcome.PROCESSED;
        inbox.processReceived();
        assertThat(inbox.findByStatus(InboxStatus.PROCESSED)).hasSize(2);
    }

    @Test
    void 처리하던_프로세스가_죽으면_같은_메시지를_다시_처리한다() {
        receive(PAID);
        handler.behavior = message -> {
            throw new ProcessDied();
        };
        assertThatThrownBy(inbox::processReceived).isInstanceOf(ProcessDied.class);
        handler.behavior = message -> Outcome.PROCESSED;
        clock.advance(Duration.ofMinutes(1));
        inbox.processReceived();
        assertThat(handledIds()).containsExactly("evt-1", "evt-1");
        assertThat(only().status()).isEqualTo(InboxStatus.PROCESSED);
    }

    @Test
    void 갓_받은_메시지는_두_프로세스가_함께_처리하지_않는다() {
        receive(PAID);
        handler.behavior = message -> {
            CompletableFuture.runAsync(inbox::processReceived).orTimeout(10, TimeUnit.SECONDS).join();
            return Outcome.PROCESSED;
        };
        inbox.processReceived();
        assertThat(handler.handled).hasSize(1);
    }

    /** 두 프로세스가 같은 목록을 읽은 뒤, 한쪽이 앞 메시지를 처리하는 동안 다른 쪽이 뒤 메시지를 끝냈다. */
    @Test
    void 목록을_읽은_뒤에_다른_프로세스가_처리한_메시지는_건너뛴다() {
        receive(PAID);
        clock.advance(Duration.ofSeconds(1));
        receive(PAID.replace("evt-1", "evt-2"));
        handler.behavior = message -> {
            if (message.eventId().equals("evt-1")) {
                CompletableFuture.runAsync(inbox::processReceived).orTimeout(10, TimeUnit.SECONDS).join();
            }
            return Outcome.PROCESSED;
        };
        inbox.processReceived();
        assertThat(handledIds()).containsExactly("evt-1", "evt-2");
    }

    @Test
    void 짝이_없거나_맡은_모듈이_없는_메시지는_담당자_목록에_오른다() throws Exception {
        receive(PAID);
        receive("{\"id\": \"evt-2\", \"type\": \"unknown\"}");
        handler.behavior = message -> Outcome.NEEDS_REVIEW;
        inbox.processReceived();

        mvc.perform(get("/admin/inbox-events").with(jwt().jwt(token -> token.subject("kim").claim("roles", List.of("FINANCE_OPERATOR")))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].lastError").value("맡은 모듈이 확인을 요청했다"))
                .andExpect(jsonPath("$[1].lastError").value("처리할 모듈이 없는 메시지다"))
                .andExpect(jsonPath("$[0].payload").doesNotExist());
        mvc.perform(get("/admin/inbox-events").with(jwt().jwt(token -> token.subject("park").claim("roles", List.of("SUPPORT_READONLY")))))
                .andExpect(status().isForbidden());
    }

    private ResultActions webhook(String body) throws Exception {
        return mvc.perform(post("/webhooks/pg/test-pg").content(body)
                .header(FakeWebhookVerifier.SIGNATURE, verifier.sign(body.getBytes(StandardCharsets.UTF_8))));
    }

    private Received receive(String body) {
        var payload = json.readTree(body);
        return inbox.receive("test-pg", new VerifiedMessage(payload.get("id").asString(), payload));
    }

    private List<String> handledIds() {
        return handler.handled.stream().map(InboxMessage::eventId).toList();
    }

    private InboxEntry only() {
        var all = Arrays.stream(InboxStatus.values()).flatMap(status -> inbox.findByStatus(status).stream()).toList();
        assertThat(all).hasSize(1);
        return all.getFirst();
    }

    private long count() {
        return jdbc.sql("SELECT count(*) FROM inbox_events").query(Long.class).single();
    }
}
