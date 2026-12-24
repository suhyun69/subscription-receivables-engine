package com.example.subscription.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import com.example.subscription.e2e.Identity.User;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/** PRD §12의 검수 시나리오를 API로 확인한다. 화면은 이번 범위가 아니므로 API 응답이 그 자리를 대신한다(P4). */
class AcceptanceTest extends ApiScenario {

    private static final LocalDate MARCH_10 = LocalDate.of(2026, 3, 10);
    private static final LocalDate MARCH_12 = LocalDate.of(2026, 3, 12);
    private static final LocalDate APRIL_2 = LocalDate.of(2026, 4, 2);

    private final User customer = User.customer(key());

    @ParameterizedTest
    @CsvSource({"2027-01-31, 2027-02-28, 2027-03-31", "2028-01-31, 2028-02-29, 2028-03-31"})
    void UAT_01_말일에_가입하면_없는_날짜는_말일로_청구하고_다시_31일로_돌아온다(LocalDate joined, LocalDate second, LocalDate third) {
        on(joined);
        billed(customer);
        on(second);
        issuance.issueDue();
        on(third);
        issuance.issueDue();
        assertThat(texts(receivables(customer), "serviceStart")).containsExactlyInAnyOrder(joined.toString(), second.toString(),
                third.toString());
        assertThat(texts(receivables(customer), "serviceEnd")).contains(second.toString(), third.toString());
    }

    @Test
    void UAT_02_기준일_변경을_취소하고_다시_예약해도_이용기간이_이어지고_회차마다_한_번만_청구한다() {
        String subscription = subscribe(customer, onSale(10_000));
        issuance.issueDue();
        JsonNode withdrawn = schedule(subscription, Map.of("type", "ANCHOR_DAY", "timing", "NEXT_CYCLE", "anchorDay", 20));
        post(customer, "/subscriptions/" + subscription + "/changes/" + id(withdrawn.get("id")) + "/cancel", reason("다시 고르기"));
        JsonNode change = schedule(subscription, Map.of("type", "ANCHOR_DAY", "timing", "NEXT_CYCLE", "anchorDay", 15));
        assertThat(change.get("effectiveDate").asString()).isEqualTo(APRIL_2.toString());

        for (LocalDate day : List.of(APRIL_2, APRIL_2, LocalDate.of(2026, 4, 15))) {
            on(day);
            issuance.issueDue();
        }
        List<JsonNode> cycles = receivables(customer).stream()
                .sorted(java.util.Comparator.comparingInt(row -> row.get("cycleNumber").asInt())).toList();
        assertThat(texts(cycles, "serviceStart")).containsExactly("2026-03-02", "2026-04-02", "2026-04-15");
        assertThat(texts(cycles, "serviceEnd")).containsExactly("2026-04-02", "2026-04-15", "2026-05-15");
        // 줄어든 회차는 미리 본 금액으로, 나머지는 한 달 금액으로 청구한다.
        assertThat(cycles).extracting(row -> row.get("principal").asLong())
                .containsExactly(10_000L, money(change.at("/preview/amount")), 10_000L);
        assertThat(money(change.at("/preview/amount"))).isBetween(1L, 9_999L);
    }

    @Test
    void UAT_03_가격을_올려도_기존_고객은_그대로이고_새로_가입한_고객부터_오른_가격이다() {
        String plan = plan();
        String old = planVersion(plan, 10_000, today());
        post(CATALOG, "/admin/plans/" + plan + "/start-sale", reason("출시"));
        subscribe(customer, old);
        issuance.issueDue();
        String raised = planVersion(plan, 12_000, MARCH_10);
        User newcomer = User.customer(key());
        trySubscribe(newcomer, raised, Map.of()).rejected(409, "INVALID_STATE");

        on(MARCH_10);
        subscribe(newcomer, raised);
        on(APRIL_2);
        issuance.issueDue();
        assertThat(receivables(customer)).extracting(row -> row.get("principal").asLong()).containsExactly(10_000L, 10_000L);
        assertThat(receivables(newcomer)).extracting(row -> row.get("principal").asLong()).containsExactly(12_000L);
    }

    @Test
    void UAT_04_완납한_뒤_올리면_남은_기간의_차액만_7일_뒤_기한으로_청구하고_자동으로_결제한다() {
        String premium = onSale(12_000);
        String subscription = subscribe(customer, onSale(10_000));
        issuance.issueDue();
        String receivable = receivables(customer).getFirst().get("receivableId").asString();
        deposit(customer, 10_000, receivable);
        User overdue = User.customer(key());
        String unpaid = subscribe(overdue, onSale(10_000));
        issuance.issueDue();

        on(MARCH_12);
        // 21일/31일: 12,000원의 8,129원에서 10,000원의 6,774원을 뺀다.
        JsonNode charge = upgrade(customer, subscription, premium);
        assertThat(money(charge.get("amount"))).isEqualTo(1_355);
        assertThat(charge.get("dueDate").asString()).isEqualTo("2026-03-19");
        JsonNode invoice = get(customer, "/invoices/" + id(charge.get("invoiceId"))).get("invoice");
        assertThat(invoice.get("kind").asString()).isEqualTo("DEBIT_NOTE");
        assertThat(list(invoice.get("lines"))).extracting(line -> money(line.get("amount"))).containsExactly(-6_774L, 8_129L);
        assertThat(amounts(customer, receivable)).isEqualTo("11355/10000/0/1355");
        assertThat(get(COLLECTOR, "/admin/dunning-cases/" + receivable).at("/collection/nextAttemptOn").asString())
                .isEqualTo(MARCH_12.toString());

        // 미수가 남은 채 올리면 기한과 연체가 그대로다.
        assertThat(upgrade(overdue, unpaid, premium).get("dueDate").asString()).isEqualTo("2026-03-09");
        assertThat(receivables(overdue).getFirst().get("overdue").asBoolean()).isTrue();

        registerCard(customer);
        payments.collectDue();
        assertThat(amounts(customer, receivable)).isEqualTo("11355/11355/0/0");
    }

    @Test
    void UAT_05_정률을_먼저_정액을_나중에_빼고_예정과_확정이_같다() {
        String discount = policy("DISCOUNT", Map.of("percent", 10, "fixedAmount", Map.of("amount", 500), "cycles", 3));
        String subscription = id(trySubscribe(customer, onSale(10_000), Map.of("discountPolicyId", discount)).ok().get("id"));
        String cycles = "/subscriptions/" + subscription + "/cycles";
        long expected = money(get(customer, cycles).at("/upcoming/expected/total"));
        issuance.issueDue();

        JsonNode invoice = get(customer, cycles).at("/issued/0/documents/0");
        assertThat(list(invoice.get("lines"))).extracting(line -> line.get("type").asString() + " " + money(line.get("amount")))
                .containsExactly("PLAN_FEE 10000", "PERCENT_DISCOUNT -1000", "FIXED_DISCOUNT -500");
        assertThat(money(invoice.get("amount"))).isEqualTo(8_500).isEqualTo(expected);
    }

    @Test
    void UAT_06_같은_회차의_청구를_동시에_여러_번_요청해도_청구와_채권은_하나다() {
        String subscription = subscribe(customer, onSale(10_000));
        CompletableFuture.allOf(Stream.generate(() -> CompletableFuture.runAsync(issuance::issueDue)).limit(4)
                .toArray(CompletableFuture[]::new)).join();
        issuance.issueDue();
        assertThat(receivables(customer)).hasSize(1);
        JsonNode issued = get(customer, "/subscriptions/" + subscription + "/cycles").get("issued");
        assertThat(issued.size()).isEqualTo(1);
        assertThat(issued.at("/0/documents").size()).isEqualTo(1);
    }

    @Test
    void UAT_07_결제_결과를_모르면_실패로_보거나_다시_결제하지_않고_웹훅으로_확인한_뒤_한_번만_수납한다() {
        registerCard(customer);
        String receivable = billed(customer);
        provider.willRespond(Behavior.KEEP_PROCESSING);
        payments.collectDue();
        tryPost(customer, "/receivables/" + receivable + "/payments", Map.of()).rejected(409, "RESULT_PENDING");
        on(LocalDate.of(2026, 3, 5));
        payments.verifyUnresolved();
        payments.collectDue();
        JsonNode dunning = get(COLLECTOR, "/admin/dunning-cases/" + receivable);
        assertThat(dunning.at("/collection/status").asString()).isEqualTo("VERIFYING");
        assertThat(texts(list(dunning.get("attempts")), "status")).containsExactly("UNKNOWN");
        assertThat(amounts(customer, receivable)).isEqualTo("10000/0/0/10000");

        String requestKey = dunning.at("/attempts/0/requestKey").asString();
        provider.finish("charge:" + requestKey);
        var message = Map.of("eventId", "evt-1", "type", "PAYMENT", "requestKey", requestKey);
        receiveWebhook(message, false).rejected(403, "FORBIDDEN");
        inbox.processReceived();
        assertThat(amounts(customer, receivable)).isEqualTo("10000/0/0/10000");
        for (int i = 0; i < 2; i++) {
            assertThat(receiveWebhook(message, true).status()).isEqualTo(200);
            inbox.processReceived();
        }
        payments.verifyUnresolved();
        assertThat(amounts(customer, receivable)).isEqualTo("10000/10000/0/0");
        assertThat(received(customer)).isEqualTo("10000/0/10000/0");
        assertThat(provider.approvedCount()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"DECLINE_METHOD, METHOD_INVALID, NEEDS_METHOD", "DECLINE_LIMIT, LIMIT_EXCEEDED, WAITING_RETRY",
            "DECLINE_TRANSIENT, TRANSIENT, WAITING_RETRY"})
    void UAT_08_실패한_원인에_따라_다시_결제하거나_결제수단을_바꾸도록_안내한다(Behavior behavior, String failure, String status) {
        registerCard(customer);
        String receivable = billed(customer);
        provider.willRespond(behavior);
        payments.collectDue();
        JsonNode dunning = get(COLLECTOR, "/admin/dunning-cases/" + receivable);
        assertThat(dunning.at("/collection/status").asString()).isEqualTo(status);
        assertThat(dunning.at("/attempts/0/failureClass").asString()).isEqualTo(failure);
        deliveries.notifyCustomers();
        assertThat(texts(list(get(customer, "/customers/" + customer.customerId() + "/notifications")), "content"))
                .anyMatch(content -> content.contains("결제수단을 변경하거나"));

        on(LocalDate.of(2026, 3, 3));
        payments.collectDue();
        if (status.equals("NEEDS_METHOD")) {
            assertThat(amounts(customer, receivable)).isEqualTo("10000/0/0/10000");
            registerCard(customer);
            payments.collectDue();
        }
        assertThat(amounts(customer, receivable)).isEqualTo("10000/10000/0/0");
        assertThat(texts(list(get(COLLECTOR, "/admin/dunning-cases/" + receivable).get("attempts")), "status"))
                .containsExactlyInAnyOrder("FAILED", "SUCCEEDED");
    }

    /** 카드는 남은 금액 전부만 결제하므로, 6,000원을 카드로 낸 뒤 4,000원을 추가 청구해 같은 상태를 만든다. */
    @Test
    void UAT_09_카드와_계좌로_나눠_내도_미수잔액이_맞고_넘친_돈은_미충당으로_남는다() {
        registerCard(customer);
        subscribe(customer, onSale(6_000));
        issuance.issueDue();
        String receivable = receivables(customer).getFirst().get("receivableId").asString();
        payments.collectDue();
        approved(post(FINANCE, "/admin/receivables/" + receivable + "/charges", amount(4_000, "추가 이용")));
        deposit(customer, 2_000, receivable);
        assertThat(amounts(customer, receivable)).isEqualTo("10000/8000/0/2000");
        assertThat(receivable(customer, receivable).get("state").asString()).isEqualTo("PARTIALLY_PAID");
        deposit(customer, 3_000, receivable);
        assertThat(amounts(customer, receivable)).isEqualTo("10000/10000/0/0");
        assertThat(received(customer)).isEqualTo("11000/0/10000/1000");
        assertThat(texts(receipts(customer).stream().map(row -> row.get("receipt")).toList(), "method"))
                .containsExactlyInAnyOrder("CARD", "BANK_TRANSFER", "BANK_TRANSFER");
    }

    @Test
    void UAT_10_자동결제와_계좌입금이_겹치면_채권만큼만_충당하고_넘친_돈을_따로_관리한다() {
        registerCard(customer);
        String receivable = billed(customer);
        provider.willRespond(Behavior.APPROVE_THEN_LOSE_RESPONSE);
        payments.collectDue();
        deposit(customer, 10_000, receivable);
        payments.verifyUnresolved();
        assertThat(amounts(customer, receivable)).isEqualTo("10000/10000/0/0");
        assertThat(received(customer)).isEqualTo("20000/0/10000/10000");
        assertThat(get(customer, "/me/billing-summary").at("/totals/unallocated").asLong()).isEqualTo(10_000);
    }

    @Test
    void UAT_11_완납한_청구를_감액하고_환불해도_채권과_수납에서_한_번씩만_줄어든다() {
        registerCard(customer);
        String receivable = billed(customer);
        payments.collectDue();
        String receipt = id(receipts(customer).getFirst().at("/receipt/id"));
        String refund = "/admin/receipts/" + receipt + "/refunds";
        tryPost(FINANCE, refund, amount(3_000, "반환")).rejected(409, "BALANCE_CHANGED");

        approved(post(FINANCE, "/admin/receivables/" + receivable + "/adjustments", amount(3_000, "장애 보상")));
        assertThat(received(customer)).isEqualTo("10000/0/7000/3000");
        approved(post(FINANCE, refund, amount(3_000, "감액분 반환")));
        refunds.sendRequested();

        assertThat(amounts(customer, receivable)).isEqualTo("7000/7000/0/0");
        assertThat(received(customer)).isEqualTo("10000/3000/7000/0");
        assertThat(texts(list(get(FINANCE, "/admin/refunds?receiptId=" + receipt)), "status")).containsExactly("SUCCEEDED");
        assertThat(movements(receivable)).containsExactly("ORIGIN 10000", "ALLOCATE -10000", "UNALLOCATE 3000", "CREDIT -3000");
    }

    @Test
    void UAT_12_미납인_채로_해지하면_새_청구는_멈추고_기존_채권은_남아_받을_수_있다() {
        String subscription = subscribe(customer, onSale(10_000));
        issuance.issueDue();
        String receivable = receivables(customer).getFirst().get("receivableId").asString();
        schedule(subscription, Map.of("type", "CANCEL", "timing", "NEXT_CYCLE"));
        on(LocalDate.of(2026, 5, 2));
        issuance.issueDue();
        assertThat(get(customer, "/subscriptions/" + subscription).at("/subscription/status").asString()).isEqualTo("CANCELLED");
        assertThat(receivables(customer)).hasSize(1);
        assertThat(amounts(customer, receivable)).isEqualTo("10000/0/0/10000");
        deposit(customer, 10_000, receivable);
        assertThat(amounts(customer, receivable)).isEqualTo("10000/10000/0/0");
        assertThat(get(customer, "/subscriptions/" + subscription).at("/subscription/status").asString()).isEqualTo("CANCELLED");
    }

    @Test
    void UAT_13_잘못_충당한_것을_취소하고_다시_충당하면_사유와_원래_기록이_남고_잔액이_맞는다() {
        String wrong = billed(customer);
        subscribe(customer, onSale(10_000));
        issuance.issueDue();
        String right = receivables(customer).stream().map(row -> row.get("receivableId").asString())
                .filter(id -> !id.equals(wrong)).findFirst().orElseThrow();
        JsonNode state = deposit(customer, 10_000, wrong);
        on(MARCH_10);
        post(COLLECTOR, "/admin/allocations/" + id(state.at("/allocations/0/id")) + "/reverse", reason("다른 청구의 입금"));
        JsonNode after = post(COLLECTOR, "/admin/receipts/" + id(state.at("/receipt/id")) + "/allocations",
                Map.of("allocations", List.of(Map.of("receivableId", right, "amount", 10_000)), "reason", "바로잡음"));

        assertThat(amounts(customer, wrong)).isEqualTo("10000/0/0/10000");
        assertThat(amounts(customer, right)).isEqualTo("10000/10000/0/0");
        assertThat(received(customer)).isEqualTo("10000/0/10000/0");
        assertThat(movements(wrong)).containsExactly("ORIGIN 10000", "ALLOCATE -10000", "UNALLOCATE 10000");
        assertThat(texts(list(after.get("allocations")), "reason")).contains("입금 확인", "바로잡음");
        // 돈을 옮기기 전날의 답은 그때 충당돼 있던 그대로다(Q54).
        assertThat(balanceOn(wrong, MARCH_10.minusDays(1), "")).isZero();
        assertThat(balanceOn(right, MARCH_10.minusDays(1), "")).isEqualTo(10_000);
    }

    @Test
    void UAT_14_기준일까지의_내역을_더한_값이_그날의_잔액이고_그때_알던_답도_다시_볼_수_있다() {
        String receivable = billed(customer);
        on(LocalDate.of(2026, 3, 5));
        deposit(customer, 4_000, receivable);
        on(MARCH_10);
        String knownAt = clock.instant().toString();
        approved(post(FINANCE, "/admin/receivables/" + receivable + "/adjustments", amount(1_000, "보상")));
        var late = new HashMap<String, Object>(Map.of("customerId", customer.customerId(), "method", "BANK_TRANSFER", "source", "kb",
                "sourceAccount", "123-45", "externalTxnId", key(), "payerName", "홍길동", "proofRef", "입금 내역",
                "receivedAt", "2026-03-04T03:00:00Z", "amount", 2_000, "receivableIds", List.of(receivable)));
        late.put("reason", "늦게 확인한 입금");
        clock.advance(java.time.Duration.ofSeconds(1));
        post(COLLECTOR, "/admin/deposits", late);

        assertThat(balanceOn(receivable, LocalDate.of(2026, 3, 1), "")).isZero();
        assertThat(balanceOn(receivable, LocalDate.of(2026, 3, 3), "")).isEqualTo(10_000);
        assertThat(balanceOn(receivable, LocalDate.of(2026, 3, 4), "")).isEqualTo(8_000);
        assertThat(balanceOn(receivable, LocalDate.of(2026, 3, 5), "")).isEqualTo(4_000);
        assertThat(balanceOn(receivable, MARCH_10, "")).isEqualTo(3_000);
        assertThat(balanceOn(receivable, LocalDate.of(2026, 3, 5), "&knownAt=" + knownAt)).isEqualTo(6_000);
        for (int day = 1; day <= 10; day++) {
            LocalDate date = LocalDate.of(2026, 3, day);
            long sum = list(get(FINANCE, "/admin/receivables/" + receivable + "/movements?asOfDate=" + date)).stream()
                    .mapToLong(movement -> money(movement.get("amount"))).sum();
            assertThat(balanceOn(receivable, date, "")).as(date.toString()).isEqualTo(sum);
        }
    }

    @Test
    void UAT_15_청구를_취소하고_다시_발행하면_관계가_남고_같은_돈을_두_번_받지_않는다() {
        String subscription = subscribe(customer, onSale(10_000));
        issuance.issueDue();
        String receivable = receivables(customer).getFirst().get("receivableId").asString();
        String receipt = id(deposit(customer, 10_000, receivable).at("/receipt/id"));
        String cycles = "/subscriptions/" + subscription + "/cycles";
        String original = id(get(customer, cycles).at("/issued/0/documents/0/id"));
        var replacement = Map.of("lines", List.of(Map.of("type", "PLAN_FEE", "amount", 8_000, "description", "이용료")),
                "dueDate", "2026-03-19", "reallocate", false);
        approved(post(FINANCE, "/admin/invoices/" + original + "/void", Map.of("replacement", replacement, "reason", "금액 오류")));

        List<JsonNode> documents = list(get(customer, cycles).at("/issued/0/documents"));
        assertThat(texts(documents, "kind")).containsExactly("ORIGINAL", "VOID_NOTE", "REPLACEMENT");
        assertThat(id(documents.get(1).get("voidsId"))).isEqualTo(original);
        assertThat(id(documents.get(2).get("replacesId"))).isEqualTo(original);
        assertThat(receivables(customer)).hasSize(1);
        assertThat(received(customer)).isEqualTo("10000/0/0/10000");
        post(COLLECTOR, "/admin/receipts/" + receipt + "/allocations",
                Map.of("allocations", List.of(Map.of("receivableId", receivable, "amount", 8_000)), "reason", "다시 충당"));
        assertThat(amounts(customer, receivable)).isEqualTo("8000/8000/0/0");
        assertThat(received(customer)).isEqualTo("10000/0/8000/2000");
        tryPost(FINANCE, "/admin/invoices/" + original + "/reissue", Map.of("replacement", replacement, "reason", "또 발행"))
                .rejected(409, "INVALID_STATE");
    }

    @Test
    void UAT_16_결제사의_정산금과_수수료는_미납이나_수납이_되지_않고_맞지_않는_거래는_차이로_관리한다() {
        registerCard(customer);
        String receivable = billed(customer);
        payments.collectDue();
        JsonNode receipt = receipts(customer).getFirst().get("receipt");
        assertThat(external(receipt.get("source").asString(), receipt.get("sourceAccount").asString(),
                receipt.get("externalTxnId").asString(), "CARD_PAYMENT", 10_000).at("/transaction/result").asString()).isEqualTo("MATCHED");
        on(LocalDate.of(2026, 3, 4));
        assertThat(external("fake", "fake-merchant", "fee-1", "PROVIDER_FEE", 300).at("/transaction/result").asString())
                .isEqualTo("NOT_CUSTOMER_MONEY");
        assertThat(external("kb", "123-45", "settle-1", "PROVIDER_SETTLEMENT", 9_700).at("/transaction/result").asString())
                .isEqualTo("NOT_CUSTOMER_MONEY");
        assertThat(list(get(FINANCE, "/admin/reconciliation-cases"))).isEmpty();

        JsonNode missing = external("kb", "123-45", "unknown-1", "BANK_DEPOSIT", 5_000);
        assertThat(missing.at("/transaction/result").asString()).isEqualTo("DIFFERENT");
        assertThat(missing.at("/cases/0/status").asString()).isEqualTo("OPEN");
        assertThat(missing.at("/cases/0/categories/0").asString()).isEqualTo("MISSING");
        assertThat(amounts(customer, receivable)).isEqualTo("10000/10000/0/0");
        assertThat(received(customer)).isEqualTo("10000/0/10000/0");
    }

    @Test
    void UAT_17_상각한_채권을_일부_회수해도_원래_채권과_상각_이력이_남는다() {
        String receivable = billed(customer);
        approved(post(FINANCE, "/admin/receivables/" + receivable + "/writeoffs", amount(10_000, "연락 두절")));
        assertThat(amounts(customer, receivable)).isEqualTo("10000/0/10000/0");
        String writeOff = id(list(get(FINANCE, "/admin/receivables/" + receivable + "/movements")).getLast().get("id"));
        approved(post(FINANCE, "/admin/receivables/" + receivable + "/writeoffs/" + writeOff + "/reversals", amount(4_000, "일부 납부")));
        deposit(customer, 4_000, receivable);
        assertThat(amounts(customer, receivable)).isEqualTo("10000/4000/6000/0");
        assertThat(movements(receivable)).containsExactly("ORIGIN 10000", "WRITE_OFF -10000", "REVERSE_WRITE_OFF 4000", "ALLOCATE -4000");
    }

    @Test
    void UAT_18_권한이_없으면_금액을_고칠_수_없고_이유를_알려_주며_스스로_승인할_수도_없다() {
        String receivable = billed(customer);
        String credit = "/admin/receivables/" + receivable + "/adjustments";
        for (User user : List.of(SUPPORT, COLLECTOR, OPERATOR, APPROVER, customer)) {
            tryPost(user, credit, amount(1_000, "보상")).rejected(403, "FORBIDDEN");
        }
        User both = User.staff("choi", "FINANCE_OPERATOR", "APPROVER");
        String approval = "/admin/approvals/" + id(post(both, credit, amount(1_000, "보상")).get("id"));
        tryPost(both, approval + "/approve", reason("확인")).rejected(403, "FORBIDDEN");
        tryPost(both, approval + "/execute", Map.of()).rejected(409, "NOT_APPROVED");
        assertThat(movements(receivable)).containsExactly("ORIGIN 10000");
    }

    @Test
    void 토큰이_없거나_기한이_지났거나_모르는_키로_서명했으면_거부하고_고객은_본인의_것만_본다() {
        billed(customer);
        String path = "/me/billing-summary";
        assertThat(call("GET", path, Map.of(), null).status()).isEqualTo(401);
        for (String token : List.of(Identity.token(customer, Identity.signingKey(), Instant.now().minusSeconds(600)),
                Identity.token(customer, Identity.UNKNOWN_KEY, Instant.now().plusSeconds(600)))) {
            assertThat(call("GET", path, Map.of("Authorization", "Bearer " + token), null).status()).isEqualTo(401);
        }
        assertThat(get(customer, path).at("/totals/outstanding").asLong()).isEqualTo(10_000);
        User other = User.customer(key());
        assertThat(get(other, path).at("/totals/outstanding").asLong()).isZero();
        tryGet(other, "/customers/" + customer.customerId() + "/notifications").rejected(404, "NOT_FOUND");
        assertThat(call("GET", "/actuator/health", Map.of(), null).status()).isEqualTo(200);
    }

    /** 예상 결과를 확인하고 예약한다. */
    private JsonNode schedule(String subscription, Map<String, Object> change) {
        String path = "/subscriptions/" + subscription + "/changes";
        var confirmed = new HashMap<>(change);
        confirmed.put("previewDigest", post(customer, path + "/preview", change).get("digest").asString());
        confirmed.put("reason", "고객 요청");
        return post(customer, path, confirmed);
    }

    private JsonNode upgrade(User owner, String subscription, String planVersion) {
        String digest = post(owner, "/subscriptions/" + subscription + "/changes/preview",
                Map.of("type", "PLAN", "timing", "IMMEDIATE", "planVersionId", planVersion)).get("digest").asString();
        return post(owner, "/subscriptions/" + subscription + "/upgrades",
                Map.of("planVersionId", planVersion, "previewDigest", digest, "reason", "올리기"));
    }

    private JsonNode external(String source, String account, String txn, String type, long amount) {
        return post(FINANCE, "/admin/external-transactions", Map.of("source", source, "account", account, "externalTxnId", txn,
                "type", type, "amount", amount, "occurredAt", clock.instant().toString(), "reason", "정산 내역"));
    }

    private long balanceOn(String receivable, LocalDate date, String knownAt) {
        return get(FINANCE, "/admin/receivables/" + receivable + "/balance?asOfDate=" + date + knownAt).get("balance").asLong();
    }

    private static Map<String, Object> amount(long amount, String reason) {
        return Map.of("amount", amount, "reason", reason);
    }
}
