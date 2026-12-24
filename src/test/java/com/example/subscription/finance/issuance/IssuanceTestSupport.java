package com.example.subscription.finance.issuance;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.ChangePreview;
import com.example.subscription.subscription.application.ChangeRequest;
import com.example.subscription.subscription.application.ChangeService;
import com.example.subscription.subscription.application.ChangeService.ConfirmedChange;
import com.example.subscription.subscription.application.ChangeTiming;
import com.example.subscription.subscription.application.ChangeType;
import com.example.subscription.subscription.application.ScheduledChange;
import com.example.subscription.subscription.application.SubscriptionService;
import com.example.subscription.subscription.application.SubscriptionService.NewSubscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 앞 단계의 실제 모듈로 구독을 시작한다. 월 10,000원이고 2026년 3월 2일에 가입한다. 첫 회차는 3/2~4/2의 31일이다. */
@IntegrationTest
@Import(RecordedSchedule.class)
abstract class IssuanceTestSupport {

    static final Actor OPERATOR = new Actor("kim", Set.of(Role.SUBSCRIPTION_OPERATOR), null);
    static final LocalDate JOINED = LocalDate.of(2026, 3, 2);
    static final LocalDate NEXT = LocalDate.of(2026, 4, 2);

    final CustomerId customer = CustomerId.newId();
    final Actor self = new Actor("customer", Set.of(Role.CUSTOMER), customer);

    @Autowired
    CycleIssuance issuance;
    @Autowired
    SubscriptionService service;
    @Autowired
    ChangeService changes;
    @Autowired
    SubscriptionQueries subscriptions;
    @Autowired
    BillingQueries billing;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    ReceivableLedger ledger;
    @Autowired
    ReceiptLedger receipts;
    @Autowired
    Operations operations;
    @Autowired
    RecordedSchedule schedule;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MutableClock clock;

    PlanVersionId basic;
    PlanVersionId cheap;
    PlanVersionId premium;
    PolicyVersionId billingPolicy;
    PolicyVersionId dunningPolicy;

    @BeforeEach
    void policies() {
        basic = data.planVersion(Money.won(10_000));
        cheap = data.planVersion(Money.won(6_000));
        premium = data.planVersion(Money.won(12_000));
        billingPolicy = data.policy("BILLING", "{\"dueAfterDays\": 7}");
        dunningPolicy = data.policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}");
    }

    SubscriptionId start() {
        return start(customer, null);
    }

    SubscriptionId start(CustomerId owner, PolicyVersionId discount) {
        return service.start(new NewSubscription(owner, basic, billingPolicy, discount, dunningPolicy), "가입", key(), OPERATOR).id();
    }

    /** 첫 회차를 확정한 구독. */
    SubscriptionId startedWithFirstCycle() {
        SubscriptionId id = start();
        issuance.issueDue();
        tick();
        return id;
    }

    void issueOn(LocalDate date) {
        clock.moveTo(date);
        issuance.issueDue();
    }

    ScheduledChange reserve(SubscriptionId id, ChangeType type, PlanVersionId plan, Integer anchorDay) {
        var request = new ChangeRequest(type, ChangeTiming.NEXT_CYCLE, plan, anchorDay);
        var change = changes.schedule(id, new ConfirmedChange(request, changes.preview(id, request, self).digest(), "고객 요청", null),
                key(), self);
        tick();
        return change;
    }

    ChangePreview previewUpgrade(SubscriptionId id, PlanVersionId plan) {
        return changes.preview(id, upgradeTo(plan), self).preview();
    }

    String digest(SubscriptionId id, PlanVersionId plan) {
        return changes.preview(id, upgradeTo(plan), self).digest();
    }

    static ChangeRequest upgradeTo(PlanVersionId plan) {
        return new ChangeRequest(ChangeType.PLAN, ChangeTiming.IMMEDIATE, plan, null);
    }

    List<BillingCycle> finalized(SubscriptionId id) {
        return billing.cyclesOf(id).stream().filter(BillingCycle::finalized).toList();
    }

    Invoice original(BillingCycle cycle) {
        return billing.invoicesOf(cycle.id()).stream().filter(invoice -> invoice.kind() == Invoice.Kind.ORIGINAL)
                .reduce((a, b) -> {
                    throw new AssertionError("원본이 둘이다: " + cycle);
                }).orElseThrow();
    }

    Receivable receivable(SubscriptionId id, int cycleNumber) {
        return receivables.findByCycle(finalized(id).get(cycleNumber - 1).id()).orElseThrow();
    }

    /** 입금받아 그 채권에 충당한다. */
    void pay(Receivable target, long amount) {
        operations.execute(new OperationCommand(OperationType.RECORD_RECEIPT, key(), "입금", OPERATOR, customer, null, "입금"),
                Void.class, context -> {
                    var receipt = receipts.record(context, new NewReceipt(customer, NewReceipt.Method.BANK_TRANSFER, "bank",
                            "account", key(), null, "proof", context.recordedAt(), Money.won(amount))).id();
                    var allocation = receipts.allocate(context, receipt, target.id(), Money.won(amount), "입금");
                    ledger.post(context, target.id(),
                            NewMovement.ofAllocation(MovementKind.ALLOCATE, Money.won(amount), allocation));
                    return null;
                });
        tick();
    }

    long count(String table, String condition, Object... params) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE " + condition).params(params).query(Long.class).single();
    }

    long events(String type) {
        return count("outbox_events", "type = ?", type);
    }

    Map<String, Object> payload(String type) {
        return jdbc.sql("""
                SELECT payload ->> 'amountMinor' AS amount, payload ->> 'balanceMinor' AS balance
                FROM outbox_events WHERE type = ?""").param(type).query().singleRow();
    }

    void tick() {
        clock.advance(Duration.ofSeconds(1));
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
