package com.example.subscription.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.StreamSupport;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.example.subscription.e2e.Identity.User;
import com.example.subscription.finance.issuance.CycleIssuance;
import com.example.subscription.finance.refund.RefundProcessor;
import com.example.subscription.integration.delivery.OutboxDispatcher;
import com.example.subscription.integration.inbox.Inbox;
import com.example.subscription.integration.inbox.WebhookVerifier;
import com.example.subscription.integration.notification.Notice;
import com.example.subscription.integration.notification.NotificationSender;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider;
import com.example.subscription.payment.application.PaymentProcessor;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 띄운 앱에 HTTP로만 요청하고 응답으로만 확인한다. 시각, 결제사의 반응, 주기 작업의 실행만 테스트가 정한다.
 * 월 10,000원이고 2026년 3월 2일에 시작하며 기한은 7일 뒤다.
 */
@IntegrationTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ApiScenario.Outside.class)
abstract class ApiScenario {

    static final User CATALOG = User.staff("cho", "CATALOG_OPERATOR");
    static final User OPERATOR = User.staff("park", "SUBSCRIPTION_OPERATOR");
    static final User COLLECTOR = User.staff("jung", "COLLECTION_OPERATOR");
    static final User FINANCE = User.staff("kim", "FINANCE_OPERATOR");
    static final User APPROVER = User.staff("lee", "APPROVER");
    static final User SUPPORT = User.staff("yoon", "SUPPORT_READONLY");

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @LocalServerPort
    int port;
    @Autowired
    JsonMapper json;
    @Autowired
    MutableClock clock;
    @Autowired
    FakePaymentProvider provider;
    @Autowired
    CycleIssuance issuance;
    @Autowired
    PaymentProcessor payments;
    @Autowired
    RefundProcessor refunds;
    @Autowired
    Inbox inbox;
    @Autowired
    OutboxDispatcher deliveries;
    @Autowired
    SignedWebhook webhook;

    /** 아직 정해지지 않은 외부 시스템을 대신한다. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Outside {

        @Bean
        SignedWebhook signedWebhook(JsonMapper json) {
            return new SignedWebhook(json);
        }

        @Bean
        NotificationSender notificationSender() {
            return new NotificationSender() {
                @Override
                public String channel() {
                    return "TEST";
                }

                @Override
                public void send(Notice notice) {
                    // 받았다고만 한다. 보낸 내용은 API로 확인한다.
                }
            };
        }
    }

    /** 가짜 결제사의 웹훅. 본문의 HMAC을 헤더로 보낸다. */
    static final class SignedWebhook implements WebhookVerifier {

        private final byte[] secret = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        private final JsonMapper json;

        SignedWebhook(JsonMapper json) {
            this.json = json;
        }

        @Override
        public String source() {
            return "fake";
        }

        @Override
        public Optional<VerifiedMessage> verify(HttpHeaders headers, byte[] body) {
            String signature = headers.getFirst("X-Signature");
            if (signature == null || !MessageDigest.isEqual(sign(body).getBytes(StandardCharsets.UTF_8),
                    signature.getBytes(StandardCharsets.UTF_8))) {
                return Optional.empty();
            }
            JsonNode payload = json.readTree(body);
            return Optional.of(new VerifiedMessage(payload.get("eventId").asString(), payload));
        }

        String sign(byte[] body) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret, "HmacSHA256"));
                return HexFormat.of().formatHex(mac.doFinal(body));
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @DynamicPropertySource
    static void identity(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri", Identity::jwkSetUri);
    }

    // HTTP

    record Response(int status, JsonNode body) {

        JsonNode ok() {
            assertThat(status).as(String.valueOf(body)).isEqualTo(200);
            return body;
        }

        void rejected(int expected, String code) {
            assertThat(status).as(String.valueOf(body)).isEqualTo(expected);
            assertThat(body.path("code").asString()).isEqualTo(code);
            assertThat(body.path("detail").asString()).isNotBlank();
        }
    }

    Response call(String method, String path, Map<String, String> headers, byte[] body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(30))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        try {
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body().isBlank() ? null : json.readTree(response.body()));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    Response tryGet(User user, String path) {
        return call("GET", path, Map.of("Authorization", "Bearer " + Identity.token(user)), null);
    }

    JsonNode get(User user, String path) {
        return tryGet(user, path).ok();
    }

    Response tryPost(User user, String path, String requestKey, Object body) {
        return call("POST", path, Map.of("Authorization", "Bearer " + Identity.token(user), "Idempotency-Key", requestKey,
                "Content-Type", "application/json"), json.writeValueAsBytes(body));
    }

    Response tryPost(User user, String path, Object body) {
        return tryPost(user, path, key(), body);
    }

    JsonNode post(User user, String path, Object body) {
        return tryPost(user, path, body).ok();
    }

    Response receiveWebhook(Map<String, String> payload, boolean signed) {
        byte[] body = json.writeValueAsBytes(payload);
        return call("POST", "/webhooks/pg/fake", Map.of("Content-Type", "application/json",
                "X-Signature", signed ? webhook.sign(body) : "0"), body);
    }

    // 요금제와 구독

    String plan() {
        return id(post(CATALOG, "/admin/plans", Map.of("code", "P" + SEQUENCE.incrementAndGet(), "name", "기본",
                "serviceTerms", "모든 기능")));
    }

    String planVersion(String plan, long price, LocalDate from) {
        String version = id(post(CATALOG, "/admin/plans/" + plan + "/versions",
                Map.of("price", price, "audience", "NEW_SUBSCRIBERS", "effectiveFrom", from.toString())));
        post(CATALOG, "/admin/plan-versions/" + version + "/publish", reason("발행"));
        return version;
    }

    /** 오늘부터 파는 새 요금제. */
    String onSale(long price) {
        String plan = plan();
        String version = planVersion(plan, price, today());
        post(CATALOG, "/admin/plans/" + plan + "/start-sale", reason("출시"));
        return version;
    }

    String policy(String family, Map<String, ?> config) {
        String policy = id(post(CATALOG, "/admin/policy-versions", Map.of("family", family, "code", family + SEQUENCE.incrementAndGet(),
                "effectiveFrom", today().toString(), "config", config)));
        post(CATALOG, "/admin/policy-versions/" + policy + "/publish", reason("발행"));
        return policy;
    }

    Response trySubscribe(User customer, String planVersion, Map<String, String> discount) {
        var body = new HashMap<String, Object>(Map.of("customerId", customer.customerId(), "planVersionId", planVersion,
                "billingPolicyId", policy("BILLING", Map.of("dueAfterDays", 7)),
                "dunningPolicyId", policy("DUNNING", Map.of("retryAfterDays", List.of(1, 3, 7))), "reason", "가입"));
        body.putAll(discount);
        return tryPost(OPERATOR, "/subscriptions", body);
    }

    String subscribe(User customer, String planVersion) {
        return id(trySubscribe(customer, planVersion, Map.of()).ok().get("id"));
    }

    /** 오늘 시작해 첫 회차까지 확정한 월 10,000원 구독의 채권. */
    String billed(User customer) {
        subscribe(customer, onSale(10_000));
        issuance.issueDue();
        return receivables(customer).getLast().get("receivableId").asString();
    }

    void on(LocalDate date) {
        clock.moveTo(date);
    }

    LocalDate today() {
        return clock.instant().atZone(java.time.ZoneId.of("Asia/Seoul")).toLocalDate();
    }

    void registerCard(User customer) {
        post(customer, "/payment-methods", Map.of("provider", "fake", "token", "tok-" + key(), "maskedDisplay", "국민 **** 1234"));
    }

    // 채권과 수납

    List<JsonNode> receivables(User customer) {
        return list(get(COLLECTOR, "/admin/receivables?customerId=" + customer.customerId()).get("items"));
    }

    JsonNode receivable(User customer, String id) {
        return receivables(customer).stream().filter(row -> row.get("receivableId").asString().equals(id)).findFirst().orElseThrow();
    }

    /** {@code principal/collected/writtenOff/outstanding}. 원장으로 계산한 값과 같은지도 확인한다. */
    String amounts(User customer, String id) {
        JsonNode row = receivable(customer, id);
        JsonNode ledger = get(COLLECTOR, "/admin/receivables/" + id + "/balance");
        assertThat(ledger.get("balance").asLong()).isEqualTo(row.get("outstanding").asLong());
        assertThat(ledger.get("allocated").asLong()).isEqualTo(row.get("collected").asLong());
        return row.get("principal").asLong() + "/" + row.get("collected").asLong() + "/" + row.get("writtenOff").asLong() + "/"
                + row.get("outstanding").asLong();
    }

    /** {@code received/returned/allocated/unallocated}. */
    String received(User customer) {
        JsonNode sum = get(FINANCE, "/admin/reports/summary?customerId=" + customer.customerId()).get("receipts");
        return sum.get("received").asLong() + "/" + sum.get("returned").asLong() + "/" + sum.get("allocated").asLong() + "/"
                + sum.get("unallocated").asLong();
    }

    /** 계좌로 들어온 돈을 등록하면서 채권에 차례로 충당한다. */
    JsonNode deposit(User customer, long amount, String... receivables) {
        var body = new HashMap<String, Object>(Map.of("customerId", customer.customerId(), "method", "BANK_TRANSFER",
                "source", "kb", "sourceAccount", "123-45", "externalTxnId", key(), "payerName", "홍길동", "proofRef", "입금 내역",
                "receivedAt", clock.instant().toString(), "amount", amount, "receivableIds", List.of(receivables)));
        body.put("reason", "입금 확인");
        return post(COLLECTOR, "/admin/deposits", body).get("state");
    }

    List<JsonNode> receipts(User customer) {
        return list(get(COLLECTOR, "/admin/receipts?customerId=" + customer.customerId()));
    }

    List<String> movements(String receivable) {
        return list(get(FINANCE, "/admin/receivables/" + receivable + "/movements")).stream()
                .map(movement -> movement.get("kind").asString() + " " + money(movement.get("amount"))).toList();
    }

    /** 요청한 사람이 아닌 승인자가 승인하고 실행한다. */
    JsonNode approved(JsonNode request) {
        String path = "/admin/approvals/" + id(request.get("id"));
        post(APPROVER, path + "/approve", reason("확인"));
        JsonNode executed = post(APPROVER, path + "/execute", Map.of());
        assertThat(executed.get("status").asString()).isEqualTo("EXECUTED");
        return executed;
    }

    // JSON

    static Map<String, Object> reason(String reason) {
        return Map.of("reason", reason);
    }

    static String id(JsonNode id) {
        return id.get("value").asString();
    }

    static long money(JsonNode money) {
        return money.get("amount").asLong();
    }

    static List<JsonNode> list(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).toList();
    }

    static List<String> texts(List<JsonNode> nodes, String field) {
        return nodes.stream().map(node -> node.get(field).asString()).toList();
    }

    static String key() {
        return UUID.randomUUID().toString();
    }
}
