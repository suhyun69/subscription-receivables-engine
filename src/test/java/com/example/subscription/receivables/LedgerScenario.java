package com.example.subscription.receivables;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.testing.TestData;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 원장 테스트가 함께 쓰는 동작. 외래 키에 필요한 청구 문서와 충당 기록은 SQL로 만든다. */
@TestConfiguration
public class LedgerScenario {

    public static final Actor KIM = new Actor("kim", Set.of(Role.FINANCE_OPERATOR), null);

    private final Operations operations;
    private final ReceivableLedger ledger;
    private final TestData data;
    private final JdbcClient jdbc;

    public LedgerScenario(Operations operations, ReceivableLedger ledger, TestData data, JdbcClient jdbc) {
        this.operations = operations;
        this.ledger = ledger;
        this.data = data;
        this.jdbc = jdbc;
    }

    /** 회차의 채권을 열고 원본 청구를 기록한다. 기한은 2026-03-09다. */
    public ReceivableId opened(CustomerId customer, long amount) {
        LocalDate start = LocalDate.of(2026, 3, 2);
        var subscription = data.subscription(customer, start);
        var cycle = data.finalizedCycle(subscription, 1, start, start.plusMonths(1));
        return run(customer, null, context -> {
            var id = ledger.open(context, cycle, subscription, customer, start.plusDays(7), amount == 0);
            if (amount > 0) {
                ledger.post(context, id, NewMovement.ofInvoice(MovementKind.ORIGIN, Money.won(amount), invoice(context, id, amount)));
            }
            return id;
        });
    }

    /** 순확정액을 바꾸는 변동을 한 거래로 기록한다. */
    public Movement principal(CustomerId customer, ReceivableId id, MovementKind kind, long amount, LocalDate occurredOn) {
        return run(customer, occurredOn, context -> ledger.post(context, id,
                NewMovement.ofInvoice(kind, Money.won(amount), invoice(context, id, kind.balanceSign() * amount))));
    }

    public Movement reverse(CustomerId customer, ReceivableId id, MovementKind kind, long amount, MovementId original) {
        return run(customer, null, context -> ledger.post(context, id, new NewMovement(kind, Money.won(amount),
                kind.part() == MovementKind.Part.PRINCIPAL ? invoice(context, id, kind.balanceSign() * amount) : null, null, original)));
    }

    public Movement writeOff(CustomerId customer, ReceivableId id, long amount) {
        return run(customer, null, context -> ledger.post(context, id, NewMovement.writeOff(Money.won(amount))));
    }

    public Movement allocate(CustomerId customer, ReceivableId id, long amount, LocalDate occurredOn) {
        ReceiptId receipt = data.receipt(customer, Money.won(amount));
        return run(customer, occurredOn, context -> ledger.post(context, id, NewMovement.ofAllocation(MovementKind.ALLOCATE,
                Money.won(amount), allocation(context, receipt.value(), id, amount, null))));
    }

    public Movement unallocate(CustomerId customer, ReceivableId id, long amount, AllocationId original) {
        return run(customer, null, context -> {
            UUID receipt = jdbc.sql("SELECT receipt_id FROM allocations WHERE id = ?").param(original.value())
                    .query(UUID.class).single();
            return ledger.post(context, id, NewMovement.ofAllocation(MovementKind.UNALLOCATE, Money.won(amount),
                    allocation(context, receipt, id, -amount, original.value())));
        });
    }

    public <T> T run(CustomerId customer, LocalDate occurredOn, Function<OperationContext, T> work) {
        // 저장한 JSON이 아니라 처리한 값을 그대로 돌려준다.
        var result = new Object() {
            T value;
        };
        operations.execute(new OperationCommand(OperationType.ALLOCATE, UUID.randomUUID().toString(), "내용", KIM, customer,
                occurredOn, "정정 사유"), Void.class, context -> {
                    result.value = work.apply(context);
                    return null;
                });
        return result.value;
    }

    private InvoiceId invoice(OperationContext context, ReceivableId receivable, long amount) {
        UUID snapshot = UUID.randomUUID();
        jdbc.sql("INSERT INTO pricing_snapshots VALUES (?, '{}', '{}', 'test', now())").param(snapshot).update();
        UUID cycle = jdbc.sql("SELECT cycle_id FROM receivables WHERE id = ?").param(receivable.value()).query(UUID.class).single();
        UUID root = jdbc.sql("SELECT id FROM invoices WHERE cycle_id = ? AND kind = 'ORIGINAL'").param(cycle)
                .query(UUID.class).optional().orElse(null);
        UUID id = UUID.randomUUID();
        String kind = root == null ? "ORIGINAL" : amount > 0 ? "DEBIT_NOTE" : "CREDIT_NOTE";
        jdbc.sql("""
                INSERT INTO invoices VALUES (?, ?, ?, ?, ?, CASE WHEN ? > 0 THEN DATE '2026-03-09' END, ?, NULL, NULL, ?,
                                             '사유', ?, '2026-03-02', now())""")
                .params(id, cycle, id.toString(), kind, amount, amount, root == null ? id : root, snapshot, context.id().value())
                .update();
        jdbc.sql("INSERT INTO invoice_lines VALUES (?, 1, 'ADJUSTMENT', ?, NULL, NULL, '항목')").params(id, amount).update();
        return new InvoiceId(id);
    }

    private AllocationId allocation(OperationContext context, UUID receipt, ReceivableId receivable, long amount, UUID original) {
        var id = AllocationId.newId();
        jdbc.sql("""
                INSERT INTO allocations SELECT ?, ?, r.id, r.customer_id, ?, ?, '사유', 'kim', ?, ?, now()
                FROM receivables r WHERE r.id = ?""")
                .params(id.value(), receipt, amount, original, context.id().value(), context.postingDate(), receivable.value())
                .update();
        return id;
    }

    public static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
