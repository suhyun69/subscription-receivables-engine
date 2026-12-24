package com.example.subscription.finance.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.settlement.SettlementService.Deposited;
import com.example.subscription.finance.settlement.SettlementService.Line;
import com.example.subscription.finance.settlement.SettlementService.ReceiptState;
import com.example.subscription.receivables.LedgerScenario;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.testing.TestData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 수납과 충당 테스트가 함께 쓰는 도구. 요청마다 새 요청 번호를 쓴다. */
abstract class SettlementFixture {

    static final Actor KIM = new Actor("kim", Set.of(Role.COLLECTION_OPERATOR), null);
    static final Actor PAYMENT = Actor.system("payment");
    static final Instant RECEIVED_AT = Instant.parse("2026-03-02T00:30:00Z");

    final CustomerId customer = CustomerId.newId();

    @Autowired
    SettlementService settlement;
    @Autowired
    LedgerScenario scenario;
    @Autowired
    Operations operations;
    @Autowired
    ReceiptQueries receipts;
    @Autowired
    ReceivableQueries receivables;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;

    static NewReceipt money(CustomerId owner, NewReceipt.Method method, String transaction, long amount) {
        return new NewReceipt(owner, method, method == NewReceipt.Method.CARD ? "fake" : "bank", "account-1", transaction,
                null, "proof-1", RECEIVED_AT, Money.won(amount));
    }

    static NewReceipt bank(CustomerId owner, String transaction, long amount) {
        return money(owner, NewReceipt.Method.BANK_TRANSFER, transaction, amount);
    }

    /** 결제 결과를 확인한 거래. 결제 모듈이 하는 것처럼 포트를 부른다. */
    ReceiptId cardPaid(String transaction, long amount, ReceivableId target) {
        var receipt = money(customer, NewReceipt.Method.CARD, transaction, amount);
        return operations.execute(new OperationCommand(OperationType.RESOLVE_PAYMENT, key(), receipt, PAYMENT, customer,
                BusinessTime.dateOf(RECEIVED_AT), null), ReceiptId.class,
                context -> settlement.settleConfirmedPayment(context, receipt, target));
    }

    Deposited deposit(String transaction, long amount, ReceivableId... targets) {
        return settlement.deposit(bank(customer, transaction, amount), List.of(targets), "입금 확인", key(), KIM);
    }

    ReceiptState allocate(ReceiptId id, ReceivableId receivable, long amount) {
        return settlement.allocate(id, List.of(line(receivable, amount)), "입금 대조", key(), KIM);
    }

    ReceiptState reverse(AllocationId id, Long amount) {
        return settlement.reverse(id, amount == null ? null : Money.won(amount), "잘못 충당", key(), KIM);
    }

    static Line line(ReceivableId receivable, long amount) {
        return new Line(receivable, Money.won(amount));
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    long balance(ReceivableId id) {
        return receivables.get(id).balance().amount();
    }

    /** 한 구독의 다음 회차 채권. */
    ReceivableId nextCycle(ReceivableId first, int number, long amount) {
        LocalDate start = LocalDate.of(2026, 3, 2).plusMonths(number - 1L);
        return data.receivable(data.finalizedCycle(receivables.get(first).subscriptionId(), number, start, start.plusMonths(1)),
                Money.won(amount));
    }

    long count(String from) {
        return jdbc.sql("SELECT count(*) FROM " + from).query(Long.class).single();
    }

    /**
     * 양쪽 원장이 충당 기록과 맞고 한도 안에 있다. 충당 한 줄마다 같은 거래의 수납 변동과 채권 변동이 하나씩 있다.
     */
    void assertConsistent() {
        for (Receipt receipt : ids("receipts").map(ReceiptId::new).map(receipts::get).toList()) {
            assertThat(sum("allocations WHERE receipt_id = ?", receipt.id().value())).isEqualTo(receipt.allocated().amount());
            assertThat(receipt.allocated().plus(receipt.unallocated()).plus(receipt.returned())).isEqualTo(receipt.gross());
            assertThat(receipt.available().negative()).isFalse();
        }
        for (Receivable receivable : ids("receivables").map(ReceivableId::new).map(receivables::get).toList()) {
            long allocated = receivable.allocated().amount();
            assertThat(sum("allocations WHERE receivable_id = ?", receivable.id().value())).isEqualTo(allocated);
            assertThat(sum("receivable_movements WHERE kind IN ('ALLOCATE', 'UNALLOCATE') AND receivable_id = ?",
                    receivable.id().value())).isEqualTo(-allocated);
            assertThat(receivable.balance().negative()).isFalse();
        }
        assertThat(count("""
                allocations a WHERE 1 <> (SELECT count(*) FROM receivable_movements m WHERE m.allocation_id = a.id
                        AND m.operation_id = a.operation_id AND m.receivable_id = a.receivable_id AND m.amount = -a.amount)
                    OR 1 <> (SELECT count(*) FROM receipt_movements m WHERE m.allocation_id = a.id
                        AND m.operation_id = a.operation_id AND m.receipt_id = a.receipt_id AND m.amount = -a.amount)"""))
                .isZero();
    }

    private Stream<UUID> ids(String table) {
        return jdbc.sql("SELECT id FROM " + table).query(UUID.class).list().stream();
    }

    private long sum(String from, UUID id) {
        return jdbc.sql("SELECT coalesce(sum(amount), 0)::bigint FROM " + from).param(id).query(Long.class).single();
    }
}
