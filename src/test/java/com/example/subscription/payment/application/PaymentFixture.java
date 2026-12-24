package com.example.subscription.payment.application;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider;
import com.example.subscription.payment.adapter.pg.FakePaymentProvider.Behavior;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.payment.application.port.PaymentProvider.ChargeRequest;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.payment.domain.PaymentMethod;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 결제 테스트가 함께 쓰는 도구. 첫 결제일은 3월 2일, 재시도는 1·3·7일 뒤, 납부기한은 3월 9일이다. */
abstract class PaymentFixture {

    static final LocalDate DAY = LocalDate.of(2026, 3, 2);
    static final Actor KIM = new Actor("kim", Set.of(Role.COLLECTION_OPERATOR), null);

    final CustomerId customer = CustomerId.newId();
    final Actor me = new Actor("me", Set.of(Role.CUSTOMER), customer);

    @Autowired
    PaymentStore store;
    @Autowired
    PaymentTransactions transactions;
    @Autowired
    PaymentProcessor processor;
    @Autowired
    PaymentMethodService methods;
    @Autowired
    CustomerPaymentService payments;
    @Autowired
    LostPaymentService lostPayments;
    @Autowired
    CollectionOperationService desk;
    @Autowired
    OverdueNotices overdue;
    @Autowired
    CollectionSchedule schedule;
    @Autowired
    FakePaymentProvider provider;
    @Autowired
    Settlement settlement;
    @Autowired
    ExternalRequestGate gate;
    @Autowired
    Operations operations;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    ReceivableLedger ledger;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    TestData data;
    @Autowired
    MutableClock clock;
    @Autowired
    BusinessTime time;
    @Autowired
    JdbcClient jdbc;

    /** 회수를 예약한 채권. */
    ReceivableId opened(long amount) {
        ReceivableId id = scenario.opened(customer, amount);
        PolicyVersionId policy = policy();
        in(context -> schedule.open(context, id, customer, policy, DAY));
        return id;
    }

    PolicyVersionId policy() {
        return data.policy("DUNNING", "{\"retryAfterDays\": [1, 3, 7]}");
    }

    void in(Consumer<OperationContext> work) {
        scenario.run(customer, null, context -> {
            work.accept(context);
            context.audit(new AuditEntry("TEST", "Test", UUID.randomUUID(), null,
                    "시험", context.today()));
            return null;
        });
    }

    PaymentMethod card() {
        return methods.change("fake", "tok-" + UUID.randomUUID(), "국민 **** 1234", key(), me);
    }

    void on(int day) {
        clock.moveTo(DAY.plusDays(day));
    }

    /** 그날의 작업을 실행한다. */
    void collectOn(int day) {
        on(day);
        processor.collectDue();
    }

    /** 계좌입금이 확인돼 충당된다. */
    void deposit(ReceivableId id, long amount) {
        in(context -> settlement.settleConfirmedPayment(context, new NewReceipt(customer, NewReceipt.Method.BANK_TRANSFER,
                "bank", "account-1", key(), "입금자", "proof", time.now(), Money.won(amount)), id));
    }

    /** 추가 청구를 기록하고 같은 거래에서 자동결제를 다시 예약한다. 업그레이드와 추가 청구가 하는 순서다(Q34, Q42). */
    void chargeAgain(ReceivableId id, long amount) {
        PolicyVersionId policy = policy();
        in(context -> {
            ledger.post(context, id, NewMovement.ofInvoice(MovementKind.ADD_CHARGE, Money.won(amount), invoice(context, id, amount)));
            schedule.reopen(context, id, customer, policy, context.today());
        });
    }

    private InvoiceId invoice(OperationContext context, ReceivableId id, long amount) {
        UUID invoice = UUID.randomUUID();
        UUID snapshot = UUID.randomUUID();
        jdbc.sql("INSERT INTO pricing_snapshots VALUES (?, '{}', '{}', 'test', now())").param(snapshot).update();
        jdbc.sql("""
                INSERT INTO invoices
                SELECT ?, r.cycle_id, ?, 'DEBIT_NOTE', ?, DATE '2026-03-09',
                       (SELECT i.id FROM invoices i WHERE i.cycle_id = r.cycle_id AND i.kind = 'ORIGINAL'), NULL, NULL, ?,
                       '사유', ?, '2026-03-02', now()
                FROM receivables r WHERE r.id = ?""")
                .params(invoice, invoice.toString(), amount, snapshot, context.id().value(), id.value()).update();
        jdbc.sql("INSERT INTO invoice_lines VALUES (?, 1, 'ADJUSTMENT', ?, NULL, NULL, '항목')").params(invoice, amount).update();
        return new InvoiceId(invoice);
    }

    /** 프로세스가 결제사의 응답을 받고 저장하기 전에 죽는다. 결제사만 결과를 안다. */
    Result sendThenDie(AttemptId id) {
        PaymentAttempt attempt = store.attempt(id);
        return provider.charge(new ChargeRequest(attempt.requestKey(), store.tokenOf(attempt.paymentMethodId()), attempt.amount()));
    }

    void reverseAllocations(ReceivableId id) {
        List<UUID> allocations = jdbc.sql("SELECT id FROM allocations WHERE receivable_id = ? AND amount > 0").param(id.value())
                .query(UUID.class).list();
        in(context -> allocations.forEach(allocation -> settlement.reverseAllocation(context, new AllocationId(allocation),
                Money.won(jdbc.sql("SELECT amount FROM allocations WHERE id = ?").param(allocation).query(Long.class).single()),
                "잘못 충당")));
    }

    CollectionCase collection(ReceivableId id) {
        return store.collectionCase(id);
    }

    CollectionStatus status(ReceivableId id) {
        return collection(id).status();
    }

    List<AttemptStatus> attempts(ReceivableId id) {
        return store.attemptsOf(id).stream().map(PaymentAttempt::status).toList();
    }

    PaymentAttempt last(ReceivableId id) {
        return store.attemptsOf(id).getLast();
    }

    /** 실제로 보낸 출금 요청의 수. */
    long sent(ReceivableId id) {
        return store.attemptsOf(id).stream().filter(attempt -> attempt.dispatchedAt() != null).count();
    }

    long balance(ReceivableId id) {
        return receivables.get(id).balance().amount();
    }

    long events(EventType type) {
        return jdbc.sql("SELECT count(*) FROM outbox_events WHERE type = ?").param(type.name()).query(Long.class).single();
    }

    long count(String from) {
        return jdbc.sql("SELECT count(*) FROM " + from).query(Long.class).single();
    }

    String subscriptionStatus(ReceivableId id) {
        return jdbc.sql("SELECT status FROM subscriptions WHERE id = ?").param(receivables.get(id).subscriptionId().value())
                .query(String.class).single();
    }

    static List<Behavior> times(int count, Behavior behavior) {
        return java.util.Collections.nCopies(count, behavior);
    }

    void willRespond(List<Behavior> behaviors) {
        provider.willRespond(behaviors.toArray(Behavior[]::new));
    }

    static String key() {
        return UUID.randomUUID().toString();
    }
}
