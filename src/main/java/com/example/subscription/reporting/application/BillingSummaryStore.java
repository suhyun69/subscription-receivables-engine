package com.example.subscription.reporting.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.reporting.application.BillingSummary.Allocation;
import com.example.subscription.reporting.application.BillingSummary.AllocationState;
import com.example.subscription.reporting.application.BillingSummary.AllocationStatus;
import com.example.subscription.reporting.application.BillingSummary.Attempt;
import com.example.subscription.reporting.application.BillingSummary.BillingStatus;
import com.example.subscription.reporting.application.BillingSummary.Cycle;
import com.example.subscription.reporting.application.BillingSummary.Payment;
import com.example.subscription.reporting.application.BillingSummary.Receipt;
import com.example.subscription.reporting.application.BillingSummary.ReceiptStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 고객 한 명의 자료를 읽는다. 모든 조회가 고객 번호로 거른다. 결제 토큰, 입금자 이름, 외부 거래 번호는 읽지 않는다. */
@Repository
class BillingSummaryStore {

    record Plan(String name, long price) {
    }

    private final JdbcClient jdbc;

    BillingSummaryStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** 오늘 유효한 계약 조건의 요금제. */
    Plan plan(SubscriptionId id, LocalDate today) {
        return jdbc.sql("""
                SELECT p.name, v.price FROM subscription_terms t
                JOIN plan_versions v ON v.id = t.plan_version_id JOIN plans p ON p.id = v.plan_id
                WHERE t.subscription_id = ? AND t.effective_from <= ? ORDER BY t.seq DESC LIMIT 1""")
                .params(id.value(), today).query(Plan.class).single();
    }

    Optional<String> activePaymentMethod(CustomerId customerId) {
        return jdbc.sql("SELECT masked_display FROM payment_methods WHERE customer_id = ? AND status = 'ACTIVE'")
                .param(customerId.value()).query(String.class).optional();
    }

    /** 구독마다 확정한 회차. 회차 번호 순서다. */
    Map<UUID, List<Cycle>> finalizedCycles(CustomerId customerId, LocalDate today) {
        Map<UUID, List<Cycle>> cycles = new HashMap<>();
        jdbc.sql("""
                SELECT r.*, c.cycle_number, c.service_start, c.service_end, c.billing_date,
                       EXISTS (SELECT 1 FROM invoices i WHERE i.cycle_id = c.id AND i.kind = 'VOID_NOTE')
                           AND NOT EXISTS (SELECT 1 FROM invoices i WHERE i.cycle_id = c.id AND i.kind IN ('ORIGINAL', 'REPLACEMENT')
                               AND NOT EXISTS (SELECT 1 FROM invoices v WHERE v.voids_id = i.id)) AS voided,
                       k.status AS collection_status, k.next_attempt_on,
                       a.attempt_no, a.amount AS attempt_amount, a.status AS attempt_status, a.failure_class, a.resolved_at
                FROM receivables r
                JOIN billing_cycles c ON c.id = r.cycle_id
                LEFT JOIN collection_cases k ON k.receivable_id = r.id
                LEFT JOIN LATERAL (SELECT * FROM payment_attempts p WHERE p.receivable_id = r.id
                                   ORDER BY p.attempt_no DESC LIMIT 1) a ON true
                WHERE r.customer_id = ? ORDER BY c.cycle_number""").param(customerId.value())
                .query((ResultSet row) -> {
                    cycles.computeIfAbsent(row.getObject("subscription_id", UUID.class), id -> new ArrayList<>())
                            .add(cycle(row, today));
                });
        return cycles;
    }

    /** 최근에 받은 것부터. */
    List<Receipt> receipts(CustomerId customerId) {
        Map<UUID, List<Allocation>> allocations = new HashMap<>();
        jdbc.sql("""
                SELECT a.id, a.receipt_id, a.receivable_id, a.amount, a.amount + (SELECT coalesce(sum(v.amount), 0)
                           FROM allocations v WHERE v.reverses_allocation_id = a.id)::bigint AS effective
                FROM allocations a WHERE a.customer_id = ? AND a.reverses_allocation_id IS NULL ORDER BY a.seq""")
                .param(customerId.value()).query((ResultSet row) -> {
                    allocations.computeIfAbsent(row.getObject("receipt_id", UUID.class), id -> new ArrayList<>())
                            .add(allocation(row));
                });
        return jdbc.sql("""
                SELECT id, method, received_at, gross, returned, allocated, reserved FROM receipts WHERE customer_id = ?
                ORDER BY received_at DESC, id""").param(customerId.value())
                .query((row, n) -> receipt(row, allocations.getOrDefault(row.getObject("id", UUID.class), List.of()))).list();
    }

    private static Cycle cycle(ResultSet row, LocalDate today) throws SQLException {
        var receivable = new Receivable(new ReceivableId(row.getObject("id", UUID.class)),
                new CycleId(row.getObject("cycle_id", UUID.class)), new SubscriptionId(row.getObject("subscription_id", UUID.class)),
                new CustomerId(row.getObject("customer_id", UUID.class)), date(row, "due_date"), row.getBoolean("zero_charge"),
                row.getBoolean("disputed"), money(row, "principal"), money(row, "allocated"), money(row, "written_off"),
                money(row, "balance"));
        var shown = new BillingSummary.Receivable(receivable.id().value(), receivable.state().name(), receivable.overdueOn(today),
                receivable.principal().amount(), receivable.allocated().amount(), receivable.writtenOff().amount(),
                receivable.balance().amount());
        return new Cycle(receivable.cycleId().value(), row.getInt("cycle_number"),
                row.getBoolean("voided") ? BillingStatus.VOIDED : BillingStatus.FINALIZED, false, date(row, "service_start"),
                date(row, "service_end"), date(row, "billing_date"), receivable.dueDate(), null, shown,
                // 낼 돈이 없으면 일정이 남아 있어도 결제하지 않는다(R04-07).
                new Payment(row.getString("collection_status"),
                        receivable.balance().positive() ? date(row, "next_attempt_on") : null, attempt(row)));
    }

    private static Attempt attempt(ResultSet row) throws SQLException {
        String status = row.getString("attempt_status");
        if (status == null) {
            return null;
        }
        String failure = row.getString("failure_class");
        return new Attempt(row.getInt("attempt_no"), row.getLong("attempt_amount"), status,
                failure == null ? null : FailureClass.valueOf(failure), SqlTime.get(row, "resolved_at"));
    }

    private static Allocation allocation(ResultSet row) throws SQLException {
        long amount = row.getLong("amount");
        long effective = row.getLong("effective");
        return new Allocation(row.getObject("id", UUID.class), row.getObject("receivable_id", UUID.class),
                effective == amount ? AllocationStatus.ACTIVE
                        : effective > 0 ? AllocationStatus.PARTIALLY_REVERSED : AllocationStatus.REVERSED, amount, effective);
    }

    private static Receipt receipt(ResultSet row, List<Allocation> allocations) throws SQLException {
        long gross = row.getLong("gross");
        long returned = row.getLong("returned");
        long allocated = row.getLong("allocated");
        long unallocated = gross - returned - allocated;
        ReceiptStatus status = returned == 0 ? ReceiptStatus.CONFIRMED
                : returned < gross ? ReceiptStatus.PARTIALLY_RETURNED : ReceiptStatus.RETURNED;
        AllocationState state;
        if (allocated > 0) {
            state = unallocated == 0 ? AllocationState.FULLY_ALLOCATED : AllocationState.PARTIALLY_ALLOCATED;
        } else {
            state = allocations.isEmpty() ? AllocationState.UNALLOCATED : AllocationState.REVERSED;
        }
        return new Receipt(row.getObject("id", UUID.class), NewReceipt.Method.valueOf(row.getString("method")),
                SqlTime.get(row, "received_at"), status, state, gross, returned, allocated, unallocated, row.getLong("reserved"),
                allocations);
    }

    private static LocalDate date(ResultSet row, String column) throws SQLException {
        return row.getObject(column, LocalDate.class);
    }

    private static Money money(ResultSet row, String column) throws SQLException {
        return Money.won(row.getLong(column));
    }
}
