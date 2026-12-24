package com.example.subscription.reporting.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.finance.issuance.CycleIssuance;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.SubscriptionService;
import com.example.subscription.subscription.application.SubscriptionService.NewSubscription;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * 실제 청구 확정, 두 원장, 충당으로 자료를 만든다. 월 10,000원이고 2026년 3월 2일에 시작하며 기한은 7일 뒤다.
 * 조정과 상각은 원장에 바로 기록한다. 처리할 때마다 시각이 1초씩 간다.
 */
@IntegrationTest
@Import(LedgerScenario.class)
abstract class ReportingFixture {

    static final Actor KIM = new Actor("kim", Set.of(Role.COLLECTION_OPERATOR), null);
    static final Actor OPERATOR = new Actor("park", Set.of(Role.SUBSCRIPTION_OPERATOR), null);
    static final LocalDate START = LocalDate.of(2026, 3, 2);
    static final LocalDate DUE = START.plusDays(7);

    final CustomerId customer = CustomerId.newId();
    final Actor self = new Actor("customer", Set.of(Role.CUSTOMER), customer);

    @Autowired
    ReceivableReportService reports;
    @Autowired
    BillingSummaryService summaries;
    @Autowired
    SubscriptionService subscriptions;
    @Autowired
    CycleIssuance issuance;
    @Autowired
    BillingQueries billing;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    ReceivableLedger ledger;
    @Autowired
    ReceiptLedger receipts;
    @Autowired
    Settlement settlement;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MutableClock clock;

    SubscriptionId started(CustomerId owner, long price, PolicyVersionId discount) {
        PlanVersionId plan = data.planVersion(Money.won(price));
        var request = new NewSubscription(owner, plan, data.policy("BILLING", "{\"dueAfterDays\": 7}"), discount,
                data.policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}"));
        var id = subscriptions.start(request, "가입", key(), OPERATOR).id();
        tick();
        return id;
    }

    void issueOn(LocalDate date) {
        clock.moveTo(date);
        issuance.issueDue();
        tick();
    }

    /** 3월 2일에 시작해 첫 회차를 확정한 구독의 채권. */
    ReceivableId issued(CustomerId owner, long price) {
        var id = started(owner, price, null);
        issuance.issueDue();
        tick();
        return receivable(id, 1);
    }

    ReceivableId receivable(SubscriptionId id, int cycleNumber) {
        return receivables.findByCycle(billing.cyclesOf(id).get(cycleNumber - 1).id()).orElseThrow().id();
    }

    /** @param owner 입금자를 모르면 {@code null} */
    ReceiptId received(CustomerId owner, NewReceipt.Method method, long amount) {
        return done(owner, context -> receipts.record(context, new NewReceipt(owner, method, "source", "account", key(), "홍길동",
                "proof", clock.instant(), Money.won(amount))).id());
    }

    AllocationId allocated(CustomerId owner, ReceiptId receipt, ReceivableId receivable, long amount) {
        return done(owner, context -> settlement.allocate(context, receipt, receivable, Money.won(amount), "입금 대조"));
    }

    AllocationId paid(CustomerId owner, ReceivableId receivable, NewReceipt.Method method, long amount) {
        return allocated(owner, received(owner, method, amount), receivable, amount);
    }

    void reversed(CustomerId owner, AllocationId allocation, long amount) {
        done(owner, context -> settlement.reverseAllocation(context, allocation, Money.won(amount), "잘못 충당"));
    }

    void posted(CustomerId owner, ReceivableId receivable, MovementKind kind, long amount) {
        if (kind == MovementKind.WRITE_OFF) {
            scenario.writeOff(owner, receivable, amount);
        } else {
            scenario.principal(owner, receivable, kind, amount, null);
        }
        tick();
    }

    <T> T done(CustomerId owner, Function<OperationContext, T> work) {
        T result = scenario.run(owner, null, work);
        tick();
        return result;
    }

    /** 결과를 기다리는 환불. 환불 모듈이 하는 것처럼 요청을 저장하고 금액을 묶는다. */
    RefundId refundRequested(CustomerId owner, ReceiptId receipt, long amount) {
        UUID approval = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO approval_requests (id, type, customer_id, target_id, proposal, observed_state, reason, status,
                                               requested_by, requested_at, decided_by, decided_at)
                VALUES (?, 'REFUND', ?, ?, '{}', '-', '사유', 'APPROVED', 'kim', now(), 'lee', now())""")
                .params(approval, owner.value(), receipt.value()).update();
        var id = RefundId.newId();
        jdbc.sql("""
                INSERT INTO refunds (id, receipt_id, customer_id, amount, status, provider, provider_request_key, approval_id,
                                     reason, requested_at)
                VALUES (?, ?, ?, ?, 'REQUESTED', 'fake', ?, ?, '사유', now())""")
                .params(id.value(), receipt.value(), owner.value(), amount, id.toString(), approval).update();
        done(owner, context -> {
            receipts.reserveRefund(context, receipt, id, Money.won(amount));
            return null;
        });
        return id;
    }

    void refunded(CustomerId owner, ReceiptId receipt, RefundId refund, long amount) {
        done(owner, context -> receipts.confirmReturn(context, receipt, new ReceiptLedger.Return(ReceiptLedger.ReturnKind.REFUND,
                Money.won(amount), "fake", key(), refund, context.recordedAt())));
    }

    /** 결제 모듈이 저장할 회수 일정. 그 모듈이 만든 일정이 있으면 고친다. */
    void collection(ReceivableId receivable, String status, LocalDate nextAttemptOn) {
        jdbc.sql("""
                INSERT INTO collection_cases (receivable_id, customer_id, dunning_policy_id, initial_collection_date,
                                              next_attempt_on, attempts_sent, max_attempts, status, created_at)
                SELECT r.id, r.customer_id, ?, r.due_date, ?, 0, 4, ?, now() FROM receivables r WHERE r.id = ?
                ON CONFLICT (receivable_id) DO UPDATE SET next_attempt_on = excluded.next_attempt_on, status = excluded.status""")
                .params(data.policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}").value(), nextAttemptOn, status, receivable.value())
                .update();
    }

    UUID paymentMethod(CustomerId owner, String masked) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO payment_methods VALUES (?, ?, 'fake', 'secret-token', ?, 'ACTIVE', now())")
                .params(id, owner.value(), masked).update();
        return id;
    }

    void tick() {
        clock.advance(Duration.ofSeconds(1));
    }

    static ReceivableFilter filter(CustomerId owner) {
        return new ReceivableFilter(owner, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
