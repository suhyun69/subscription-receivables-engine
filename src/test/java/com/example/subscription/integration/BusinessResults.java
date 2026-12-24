package com.example.subscription.integration;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 전달할 업무 결과를 실제 거래 실행기로 만든다. */
@TestConfiguration
public class BusinessResults {

    public static final Actor KIM = new Actor("kim", Set.of(Role.COLLECTION_OPERATOR), null);

    private final Operations operations;
    private final ReceiptLedger receipts;
    private final ReceivableLedger receivables;
    private final JdbcClient jdbc;

    public BusinessResults(Operations operations, ReceiptLedger receipts, ReceivableLedger receivables, JdbcClient jdbc) {
        this.operations = operations;
        this.receipts = receipts;
        this.receivables = receivables;
        this.jdbc = jdbc;
    }

    /** 업무 결과 하나를 저장하고 그 이벤트 번호를 돌려준다. */
    public EventId publish(CustomerId customer, EventType type, Map<String, Object> payload) {
        var aggregate = UUID.randomUUID();
        run(customer, context -> {
            context.audit(new AuditEntry("TEST", type.aggregateType(), aggregate, null, payload, context.today()));
            context.publish(new DomainEvent(type, aggregate, payload));
        });
        return new EventId(jdbc.sql("SELECT event_id FROM outbox_events WHERE aggregate_id = ?").param(aggregate)
                .query(UUID.class).single());
    }

    /** 입금을 받아 채권에 충당한다. */
    public void pay(CustomerId customer, ReceivableId receivable, long amount) {
        run(customer, context -> {
            var receipt = receipts.record(context, new NewReceipt(customer, NewReceipt.Method.BANK_TRANSFER, "bank", "account-1",
                    UUID.randomUUID().toString(), "입금자", "proof", Instant.parse("2026-03-02T00:30:00Z"), Money.won(amount)));
            var allocation = receipts.allocate(context, receipt.id(), receivable, Money.won(amount), "입금 대조");
            receivables.post(context, receivable, NewMovement.ofAllocation(MovementKind.ALLOCATE, Money.won(amount), allocation));
        });
    }

    public void run(CustomerId customer, Consumer<OperationContext> work) {
        operations.execute(new OperationCommand(OperationType.ALLOCATE, UUID.randomUUID().toString(), "내용", KIM, customer,
                null, "사유"), Void.class, context -> {
                    work.accept(context);
                    return null;
                });
    }

    /** 채권, 수납과 그 기록의 모든 값. 전달 때문에 하나라도 바뀌면 달라진다. */
    public String amounts() {
        return jdbc.sql("""
                SELECT concat_ws('|', (SELECT string_agg(t::text, ';' ORDER BY id) FROM receivables t),
                                      (SELECT string_agg(t::text, ';' ORDER BY id) FROM receivable_movements t),
                                      (SELECT string_agg(t::text, ';' ORDER BY id) FROM receipts t),
                                      (SELECT string_agg(t::text, ';' ORDER BY id) FROM allocations t))""")
                .query(String.class).single();
    }
}
