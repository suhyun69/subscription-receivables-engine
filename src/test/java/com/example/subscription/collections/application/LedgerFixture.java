package com.example.subscription.collections.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.testing.TestData;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 수납 원장 테스트가 함께 쓰는 도구. 거래마다 새 요청 번호로 실행기를 지난다. */
abstract class LedgerFixture {

    static final Actor KIM = new Actor("kim", Set.of(Role.COLLECTION_OPERATOR), null);
    static final Instant RECEIVED_AT = Instant.parse("2026-03-02T00:30:00Z");

    final CustomerId customer = CustomerId.newId();

    @Autowired
    Operations operations;
    @Autowired
    ReceiptLedger ledger;
    @Autowired
    ReceiptQueries receipts;
    @Autowired
    TestData data;
    @Autowired
    JdbcClient jdbc;

    static NewReceipt deposit(CustomerId customer, String transaction, long amount) {
        return new NewReceipt(customer, NewReceipt.Method.BANK_TRANSFER, "bank", "account-1", transaction, "입금자", "proof-1",
                RECEIVED_AT, Money.won(amount));
    }

    /** @param owner 잠글 고객. 고객을 모르면 {@code null} */
    <T> T run(CustomerId owner, Class<T> type, Function<OperationContext, T> work) {
        return operations.execute(new OperationCommand(OperationType.ALLOCATE, UUID.randomUUID().toString(), "내용", KIM, owner,
                null, "사유"), type, work::apply);
    }

    void run(CustomerId owner, Consumer<OperationContext> work) {
        run(owner, Void.class, context -> {
            work.accept(context);
            return null;
        });
    }

    ReceiptId received(CustomerId owner, long amount) {
        return record(owner, deposit(owner, UUID.randomUUID().toString(), amount)).id();
    }

    ReceiptLedger.Recorded record(CustomerId owner, NewReceipt receipt) {
        return run(owner, ReceiptLedger.Recorded.class, context -> ledger.record(context, receipt));
    }

    AllocationId allocate(ReceiptId id, ReceivableId receivable, long amount) {
        return run(customer, AllocationId.class, context -> ledger.allocate(context, id, receivable, Money.won(amount), "입금 대조"));
    }

    AllocationId reverse(AllocationId id, long amount) {
        return run(customer, AllocationId.class, context -> ledger.reverseAllocation(context, id, Money.won(amount), "잘못 충당"));
    }

    /** 묶기 전의 환불 요청. 환불 자료는 finance가 만들므로 외래 키만 채운다. */
    RefundId refund(ReceiptId receipt, long amount) {
        var id = RefundId.newId();
        var approval = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO approval_requests (id, type, customer_id, target_id, proposal, observed_state, reason, status,
                                               requested_by, requested_at)
                VALUES (?, 'REFUND', ?, ?, '{}', 's', '사유', 'PENDING', 'kim', now())""")
                .params(approval, customer.value(), receipt.value()).update();
        jdbc.sql("""
                INSERT INTO refunds (id, receipt_id, customer_id, amount, status, provider, provider_request_key, approval_id,
                                     reason, requested_at)
                VALUES (?, ?, ?, ?, 'REQUESTED', 'fake', ?, ?, '사유', now())""")
                .params(id.value(), receipt.value(), customer.value(), amount, id.toString(), approval).update();
        return id;
    }

    static ReceiptLedger.Return returned(ReceiptLedger.ReturnKind kind, long amount, String transaction, RefundId refund) {
        return new ReceiptLedger.Return(kind, Money.won(amount), "fake", transaction, refund, RECEIVED_AT);
    }

    /** 기록의 합이 저장된 금액과 같고, 나간 금액의 합이 받은 금액을 넘지 않는다. */
    void assertConsistent(ReceiptId id) {
        Receipt receipt = receipts.get(id);
        assertThat(receipt.available().negative()).isFalse();
        assertThat(receipt.allocated().plus(receipt.returned()).plus(receipt.reserved()).compareTo(receipt.gross()))
                .isLessThanOrEqualTo(0);
        assertThat(sum("SELECT sum(amount) FROM allocations WHERE receipt_id = ?", id)).isEqualTo(receipt.allocated());
        assertThat(sum("SELECT sum(amount) FROM receipt_returns WHERE receipt_id = ?", id)).isEqualTo(receipt.returned());
        assertThat(sum("SELECT sum(amount) FROM receipt_movements WHERE receipt_id = ?", id)).isEqualTo(receipt.available());

        record Movement(int seq, long amount, long availableAfter) {
        }
        List<Movement> movements = jdbc.sql("SELECT seq, amount, available_after FROM receipt_movements WHERE receipt_id = ? ORDER BY seq")
                .param(id.value()).query(Movement.class).list();
        long available = 0;
        int seq = 0;
        for (Movement movement : movements) {
            available += movement.amount();
            assertThat(movement).isEqualTo(new Movement(++seq, movement.amount(), available));
        }
    }

    long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }

    private Money sum(String sql, ReceiptId id) {
        return Money.won(jdbc.sql("SELECT coalesce((" + sql + "), 0)").param(id.value()).query(Long.class).single());
    }
}
