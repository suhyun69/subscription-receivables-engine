package com.example.subscription.finance.adjustment;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.CycleCalculator;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.billing.application.port.PricedCharge;
import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.InvoiceCorrection;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.Replacement;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.Approvals;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.testing.MutableClock;
import com.example.subscription.testing.TestData;
import com.example.subscription.testing.TestPostgres;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** 실제 청구, 채권 원장, 수납 기록 위에서 조정한다. 청구 확정과 충당은 다른 작업의 몫이라 여기서 포트로 직접 조율한다. */
abstract class AdjustmentFixture {

    static final LocalDate START = LocalDate.of(2026, 3, 2);
    static final LocalDate DUE = START.plusDays(7);
    static final Actor KIM = new Actor("kim", Set.of(Role.FINANCE_OPERATOR), null);
    static final Actor LEE = new Actor("lee", Set.of(Role.APPROVER), null);

    final CustomerId customer = CustomerId.newId();

    @Autowired
    AdjustmentRequests requests;
    @Autowired
    Approvals approvals;
    @Autowired
    Operations operations;
    @Autowired
    BillingCommands billing;
    @Autowired
    BillingQueries invoices;
    @Autowired
    CycleCalculator calculator;
    @Autowired
    SubscriptionQueries subscriptions;
    @Autowired
    ReceivableLedger ledger;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    ReceiptLedger receiptLedger;
    @Autowired
    ReceiptQueries receipts;
    @Autowired
    Settlement settlement;
    @MockitoSpyBean
    CollectionSchedule collection;
    @Autowired
    TestData data;
    @Autowired
    MutableClock clock;
    @Autowired
    JdbcClient jdbc;

    /** 청구를 확정하고 채권을 만든다. 이용기간은 3월 2일부터 한 달이고 기한은 3월 9일이다. */
    ReceivableId issued(long amount) {
        var subscription = data.subscription(customer, START);
        var term = subscriptions.termOn(subscription, START);
        return run(ReceivableId.class, context -> {
            var cycle = billing.upsertPlanned(context, subscription, calculator.plan(1, START, 2, new BillingPolicy(7)));
            Invoice original = billing.finalizeCycle(context, cycle.id(), term, null, DUE,
                    new PricedCharge(Money.won(amount), List.of(fee(amount)), Map.of()));
            var id = ledger.open(context, cycle.id(), subscription, customer, DUE, amount == 0);
            if (amount > 0) {
                ledger.post(context, id, NewMovement.ofInvoice(MovementKind.ORIGIN, Money.won(amount), original.id()));
                collection.open(context, id, customer, term.dunningPolicyId(), START);
            }
            return id;
        });
    }

    /** 돈을 받아 그중 {@code allocated}만 충당한다. */
    ReceiptId paid(ReceivableId id, long received, long allocated) {
        return run(ReceiptId.class, context -> {
            var receipt = receiptLedger.record(context, new NewReceipt(customer, NewReceipt.Method.BANK_TRANSFER, "bank",
                    "account", UUID.randomUUID().toString(), "입금자", "proof", Instant.parse("2026-03-02T00:30:00Z"),
                    Money.won(received))).id();
            if (allocated > 0) {
                allocate(context, receipt, id, allocated);
            }
            return receipt;
        });
    }

    void allocated(ReceiptId receipt, ReceivableId id, long amount) {
        run(Void.class, context -> {
            allocate(context, receipt, id, amount);
            return null;
        });
    }

    void allocate(OperationContext context, ReceiptId receipt, ReceivableId id, long amount) {
        var allocation = receiptLedger.allocate(context, receipt, id, Money.won(amount), "입금 대조");
        ledger.post(context, id, NewMovement.ofAllocation(MovementKind.ALLOCATE, Money.won(amount), allocation));
    }

    <T> T run(Class<T> type, Function<OperationContext, T> work) {
        return operations.execute(new OperationCommand(OperationType.ALLOCATE, key(), "내용", KIM, customer, null, "사유"),
                type, work::apply);
    }

    Approval credit(ReceivableId id, long amount) {
        return requests.credit(id, Money.won(amount), "장애 보상", key(), KIM);
    }

    Approval reverseCredit(ReceivableId id, MovementId credit, long amount) {
        return requests.reverseCredit(id, credit, Money.won(amount), "감액 착오", key(), KIM);
    }

    Approval addCharge(ReceivableId id, long amount) {
        return requests.addCharge(id, Money.won(amount), "누락된 이용료", key(), KIM);
    }

    /** 감액하고 그 거래의 번호를 돌려준다. */
    MovementId credited(ReceivableId id, long amount) {
        return posted(done(credit(id, amount)), id).getLast().id();
    }

    Approval writeOff(ReceivableId id, long amount) {
        return requests.writeOff(id, Money.won(amount), "회수 불가", key(), KIM);
    }

    Approval reverseWriteOff(ReceivableId id, MovementId writeOff, long amount) {
        return requests.reverseWriteOff(id, writeOff, Money.won(amount), "상각 후 입금", key(), KIM);
    }

    Approval voidInvoice(InvoiceId id) {
        return voidInvoice(id, null);
    }

    Approval voidInvoice(InvoiceId id, Replacement replacement) {
        return requests.correctInvoice(new InvoiceCorrection(id, true, replacement), "잘못 청구", key(), KIM);
    }

    Approval reissue(InvoiceId id, long amount) {
        return requests.correctInvoice(new InvoiceCorrection(id, false, replacement(amount, false)), "정정 청구", key(), KIM);
    }

    static Replacement replacement(long amount, boolean reallocate) {
        return new Replacement(List.of(fee(amount)), DUE, reallocate);
    }

    static InvoiceLine fee(long amount) {
        return new InvoiceLine(InvoiceLine.Type.PLAN_FEE, Money.won(amount), null, null, "월 요금");
    }

    Approval approve(Approval requested) {
        Approval approved = approvals.approve(requested.id(), "확인", key(), LEE);
        assertThat(approved.status()).isEqualTo(ApprovalStatus.APPROVED);
        return approved;
    }

    ApprovalStatus execute(ApprovalId id) {
        return approvals.execute(id, key(), KIM).status();
    }

    /** 승인받아 실행한다. 승인자가 본 예상 결과가 그대로 저장되는지도 확인한다. */
    Approval done(Approval requested) {
        AdjustmentEffect expected = requests.effect(requested.id(), LEE);
        approve(requested);
        Approval executed = approvals.execute(requested.id(), key(), KIM);
        assertThat(executed.status()).isEqualTo(ApprovalStatus.EXECUTED);
        assertThat(AdjustmentEffect.Amounts.of(receivables.get(expected.receivableId()))).isEqualTo(expected.after());
        assertThat(receivables.get(expected.receivableId()).dueDate()).isEqualTo(expected.dueDate());
        assertConsistent(expected.receivableId());
        return executed;
    }

    /** 승인된 요청들을 서로 다른 연결에서 동시에 실행한다. */
    List<ApprovalStatus> executeTogether(List<Approval> approved) {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(approved.size())) {
            var futures = approved.stream().map(approval -> CompletableFuture.supplyAsync(() -> {
                await(start);
                return execute(approval.id());
            }, pool)).toList();
            start.countDown();
            return futures.stream().map(CompletableFuture::join).toList();
        }
    }

    void assertAmounts(ReceivableId id, long principal, long allocated, long writtenOff) {
        assertThat(receivables.get(id).observedState()).isEqualTo("P=" + principal + ",A=" + allocated + ",W=" + writtenOff);
        assertConsistent(id);
    }

    /** 채권, 원장, 청구 문서, 충당 기록, 수납의 금액이 서로 맞는다. */
    void assertConsistent(ReceivableId id) {
        Receivable receivable = receivables.get(id);
        List<Movement> movements = receivables.movements(id);
        assertThat(sum(movements.stream().map(Movement::amount).toList())).isEqualTo(receivable.balance());
        assertThat(sum(documents(id).stream().map(Invoice::amount).toList())).isEqualTo(receivable.principal());
        assertThat(sum(receipts.effectiveAllocationsOf(id).stream().map(Allocation::effective).toList()))
                .isEqualTo(receivable.allocated());
        for (var receipt : receipts.findByCustomer(customer)) {
            Money allocated = sum(receipts.allocationsOf(receipt.id()).stream().map(Allocation::amount).toList());
            assertThat(receipt.allocated()).isEqualTo(allocated);
            assertThat(receipt.unallocated()).isEqualTo(receipt.gross().minus(allocated).minus(receipt.returned()));
        }
    }

    List<Invoice> documents(ReceivableId id) {
        return invoices.invoicesOf(cycle(id));
    }

    CycleId cycle(ReceivableId id) {
        return receivables.get(id).cycleId();
    }

    InvoiceId effective(ReceivableId id) {
        return invoices.effectiveInvoice(cycle(id)).orElseThrow().id();
    }

    /** 이 승인을 실행한 거래가 원장에 남긴 기록. */
    List<Movement> posted(Approval executed, ReceivableId id) {
        return receivables.movements(id).stream()
                .filter(movement -> movement.operationId().equals(executed.executedOperationId())).toList();
    }

    List<String> events(Approval executed) {
        return jdbc.sql("SELECT type FROM outbox_events WHERE operation_id = ? ORDER BY position")
                .param(executed.executedOperationId().value()).query(String.class).list();
    }

    /** 이 거래가 낸 조정 이벤트의 종류와 미수잔액의 변화. */
    String adjusted(Approval executed) {
        return jdbc.sql("""
                SELECT (payload ->> 'adjustment') || ':' || (payload ->> 'amountMinor') FROM outbox_events
                WHERE operation_id = ? AND type = 'RECEIVABLE_ADJUSTED'""")
                .param(executed.executedOperationId().value()).query(String.class).single();
    }

    long unallocated(ReceiptId id) {
        return receipts.get(id).unallocated().amount();
    }

    static Money sum(List<Money> amounts) {
        return amounts.stream().reduce(Money.ZERO, Money::plus);
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 다른 연결이 락을 기다리기 시작할 때까지 기다린다. */
    static void awaitBlocked() {
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            for (int i = 0; i < 200; i++) {
                try (var rows = statement.executeQuery("""
                        SELECT count(*) FROM pg_stat_activity
                        WHERE datname = current_database() AND wait_event_type = 'Lock'""")) {
                    rows.next();
                    if (rows.getInt(1) > 0) {
                        return;
                    }
                }
                Thread.sleep(25);
            }
        } catch (java.sql.SQLException | InterruptedException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError("다른 거래가 락을 기다리지 않는다");
    }
}
