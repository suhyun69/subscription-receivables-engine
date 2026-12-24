package com.example.subscription.integration;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.example.subscription.common.id.EventId;
import com.example.subscription.integration.application.port.InboxHandler;
import com.example.subscription.integration.application.port.InboxMessage;
import com.example.subscription.integration.delivery.ExternalSystem;
import com.example.subscription.integration.delivery.OutboxEvent;
import com.example.subscription.integration.inbox.WebhookVerifier;
import com.example.subscription.integration.notification.Notice;
import com.example.subscription.integration.notification.NotificationSender;
import com.example.subscription.testing.Resettable;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/** 정해지지 않은 외부 시스템, 발송사, 결제사 웹훅의 가짜 구현. */
@TestConfiguration
public class IntegrationFakes {

    /** 프로세스가 죽은 것을 흉내 낸다. 예외 처리가 잡지 못하므로 결과가 저장되지 않는다. */
    public static final class ProcessDied extends Error {
        public ProcessDied() {
            super("프로세스가 죽었다");
        }
    }

    @Bean
    FakeExternalSystem fakeExternalSystem() {
        return new FakeExternalSystem();
    }

    @Bean
    FakeNotificationSender fakeNotificationSender() {
        return new FakeNotificationSender();
    }

    @Bean
    FakeWebhookVerifier fakeWebhookVerifier(JsonMapper json) {
        return new FakeWebhookVerifier(json);
    }

    @Bean
    FakeInboxHandler fakeInboxHandler() {
        return new FakeInboxHandler();
    }

    /** 받은 것을 기억한다. {@link #beforeReceive}가 던지면 받지 못한 것이고 {@link #afterReceive}가 던지면 받은 뒤의 일이다. */
    public static final class FakeExternalSystem implements ExternalSystem, Resettable {

        public final List<OutboxEvent> received = new CopyOnWriteArrayList<>();
        public volatile Consumer<OutboxEvent> beforeReceive;
        public volatile Consumer<OutboxEvent> afterReceive;

        FakeExternalSystem() {
            reset();
        }

        @Override
        public void send(OutboxEvent event) {
            requireNoTransaction();
            beforeReceive.accept(event);
            received.add(event);
            afterReceive.accept(event);
        }

        public List<EventId> receivedIds() {
            return received.stream().map(OutboxEvent::eventId).toList();
        }

        @Override
        public void reset() {
            received.clear();
            beforeReceive = event -> {
            };
            afterReceive = event -> {
            };
        }
    }

    public static final class FakeNotificationSender implements NotificationSender, Resettable {

        public final List<Notice> sent = new CopyOnWriteArrayList<>();
        public volatile Runnable beforeSend;
        public volatile Runnable afterSend;

        FakeNotificationSender() {
            reset();
        }

        @Override
        public String channel() {
            return "TEST";
        }

        @Override
        public void send(Notice notice) {
            requireNoTransaction();
            beforeSend.run();
            sent.add(notice);
            afterSend.run();
        }

        @Override
        public void reset() {
            sent.clear();
            beforeSend = () -> {
            };
            afterSend = () -> {
            };
        }
    }

    /** 본문의 HMAC을 헤더와 비교한다. 비밀 값은 실행할 때마다 새로 만든다. */
    public static final class FakeWebhookVerifier implements WebhookVerifier {

        public static final String SIGNATURE = "X-Test-Signature";

        private final byte[] secret = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        private final JsonMapper json;

        FakeWebhookVerifier(JsonMapper json) {
            this.json = json;
        }

        @Override
        public String source() {
            return "test-pg";
        }

        @Override
        public Optional<VerifiedMessage> verify(HttpHeaders headers, byte[] body) {
            String signature = headers.getFirst(SIGNATURE);
            if (signature == null || !MessageDigest.isEqual(sign(body).getBytes(StandardCharsets.UTF_8),
                    signature.getBytes(StandardCharsets.UTF_8))) {
                return Optional.empty();
            }
            var payload = json.readTree(body);
            return Optional.of(new VerifiedMessage(payload.get("id").asString(), payload));
        }

        public String sign(byte[] body) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret, "HmacSHA256"));
                return HexFormat.of().formatHex(mac.doFinal(body));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** {@code type}이 {@code payment}인 메시지만 처리한다. */
    public static final class FakeInboxHandler implements InboxHandler, Resettable {

        public final List<InboxMessage> handled = new CopyOnWriteArrayList<>();
        public volatile Function<InboxMessage, Outcome> behavior;

        FakeInboxHandler() {
            reset();
        }

        @Override
        public boolean supports(InboxMessage message) {
            return message.payload().path("type").asString("").equals("payment");
        }

        @Override
        public Outcome handle(InboxMessage message) {
            requireNoTransaction();
            handled.add(message);
            return behavior.apply(message);
        }

        @Override
        public void reset() {
            handled.clear();
            behavior = message -> Outcome.PROCESSED;
        }
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new AssertionError("외부 호출은 DB 트랜잭션 밖에서 해야 한다");
        }
    }
}
