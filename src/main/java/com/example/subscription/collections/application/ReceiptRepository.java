package com.example.subscription.collections.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import com.example.subscription.collections.application.port.Allocation;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.DailyBalance;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.PostingDates;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 수납, 충당, 반환 기록의 저장과 조회. 금액 규칙은 {@link ReceiptLedgerService}가 판단한다. */
@Repository
class ReceiptRepository implements ReceiptQueries {

    /** 수납 취소로 기록한 반환의 출처(Q44). 외부 거래의 출처와 겹치지 않고, 거래 번호로는 수납의 번호를 쓴다. */
    static final String REVERSAL_SOURCE = "RECEIPT_REVERSAL";
    private static final String NOT_CANCELLED = " AND NOT EXISTS (SELECT 1 FROM receipt_returns v WHERE v.receipt_id = receipts.id"
            + " AND v.source = '" + REVERSAL_SOURCE + "')";
    private static final String SELECT_ALLOCATION = """
            SELECT a.*, CASE WHEN a.reverses_allocation_id IS NULL
                             THEN a.amount + coalesce((SELECT sum(c.amount) FROM allocations c
                                                       WHERE c.reverses_allocation_id = a.id), 0)::bigint
                             ELSE 0 END AS effective
            FROM allocations a
            """;

    private final JdbcClient jdbc;

    ReceiptRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @TlaVariable({"R05.recorded", "R05.cust"})
    public Receipt get(ReceiptId id) {
        return single("WHERE id = ?", id.value()).orElseThrow(() -> notFound("수납을 찾을 수 없다"));
    }

    @Override
    public Optional<Receipt> findByTransaction(String source, String sourceAccount, String externalTxnId) {
        return single("WHERE source = ? AND source_account = ? AND external_txn_id = ?" + NOT_CANCELLED, source, sourceAccount,
                externalTxnId);
    }

    /** 같은 외부 거래로 등록한 수납 전부. 취소되지 않은 것이 있으면 맨 앞이고, 취소한 것은 나중에 등록한 것부터다. */
    List<Receipt> registrations(NewReceipt receipt) {
        return receipts("""
                WHERE source = ? AND source_account = ? AND external_txn_id = ?
                ORDER BY EXISTS (SELECT 1 FROM receipt_returns v WHERE v.receipt_id = receipts.id AND v.source = ?),
                         recorded_at DESC, id""",
                receipt.source(), receipt.sourceAccount(), receipt.externalTxnId(), REVERSAL_SOURCE);
    }

    Optional<Receipt> replacementOf(ReceiptId cancelled) {
        return single("WHERE replaces_receipt_id = ?", cancelled.value());
    }

    /** 이 수납이 다시 등록한 것이면 대신한 취소된 수납. */
    Optional<ReceiptId> replaces(ReceiptId id) {
        return jdbc.sql("SELECT replaces_receipt_id FROM receipts WHERE id = ? AND replaces_receipt_id IS NOT NULL")
                .param(id.value()).query(UUID.class).optional().map(ReceiptId::new);
    }

    boolean cancelled(ReceiptId id) {
        return findReturn(REVERSAL_SOURCE, id.toString()).isPresent();
    }

    @Override
    public List<Receipt> findByCustomer(CustomerId customerId) {
        return receipts("WHERE customer_id = ? ORDER BY received_at, id", customerId.value());
    }

    @Override
    public List<Allocation> effectiveAllocationsOf(ReceivableId receivableId) {
        return allocations("WHERE a.receivable_id = ? AND a.reverses_allocation_id IS NULL ORDER BY a.seq DESC", receivableId.value())
                .stream().filter(allocation -> allocation.effective().positive()).toList();
    }

    @Override
    @TlaVariable("R05.rows")
    public List<Allocation> allocationsOf(ReceiptId receiptId) {
        return allocations("WHERE a.receipt_id = ? ORDER BY a.seq", receiptId.value());
    }

    @Override
    public PostingDates datesOf(AllocationId id) {
        return jdbc.sql("SELECT occurred_on, posting_date FROM receipt_movements WHERE allocation_id = ?").param(id.value())
                .query((row, number) -> new PostingDates(row.getObject("occurred_on", LocalDate.class),
                        row.getObject("posting_date", LocalDate.class))).single();
    }

    @Override
    public LocalDate unallocatedSince(ReceiptId id, Money amount, LocalDate today) {
        record Change(LocalDate postingDate, LocalDate occurredOn, String kind, Money amount) {
        }
        // 변동의 부호는 묶인 금액을 뺀 기준이다. 미충당액은 반환 기록의 금액으로 구한다.
        List<Change> movements = jdbc.sql("""
                SELECT m.posting_date, m.occurred_on, m.kind, coalesce(-r.amount, m.amount) AS amount
                FROM receipt_movements m LEFT JOIN receipt_returns r ON r.id = m.return_id
                WHERE m.receipt_id = ? AND m.kind IN ('RECEIVE', 'ALLOCATE', 'UNALLOCATE', 'RETURN')""").param(id.value())
                .query((row, number) -> new Change(row.getObject("posting_date", LocalDate.class),
                        row.getObject("occurred_on", LocalDate.class), row.getString("kind"), Money.won(row.getLong("amount"))))
                .list();
        var changes = new TreeMap<LocalDate, Money>();
        movements.forEach(change -> changes.merge(change.postingDate(), change.amount(), Money::plus));
        LocalDate first = DailyBalance.coveredSince(changes, amount, today);
        // 입금일이 마감돼 다음 열린 날짜에 넣은 수납이면, 충당도 입금일에 일어난 것으로 보고 마감에 따라 옮긴다.
        Change received = movements.stream().filter(change -> change.kind().equals(MovementKind.RECEIVE.name())).findFirst()
                .orElseThrow();
        return first.equals(received.postingDate()) ? received.occurredOn() : first;
    }

    @Override
    public Allocation allocation(AllocationId id) {
        return allocations("WHERE a.id = ?", id.value()).stream().findFirst()
                .orElseThrow(() -> notFound("충당을 찾을 수 없다"));
    }

    List<Receipt> findUnidentified(int limit) {
        return receipts("WHERE customer_id IS NULL ORDER BY received_at, id LIMIT ?", limit);
    }

    String proofRef(ReceiptId id) {
        return jdbc.sql("SELECT proof_ref FROM receipts WHERE id = ?").param(id.value()).query(String.class).single();
    }

    /** 거래가 끝날 때까지 수납을 잠근다. 고객을 모르는 수납은 고객 락이 없어 이 락만이 경합을 막는다. */
    Receipt lock(ReceiptId id) {
        return single("WHERE id = ? FOR UPDATE", id.value()).orElseThrow(() -> notFound("수납을 찾을 수 없다"));
    }

    /** 같은 외부 거래가 있으면 저장하지 않고 {@code false}. 저장 중인 다른 거래가 있으면 끝날 때까지 기다린다. */
    boolean insert(OperationContext context, ReceiptId id, NewReceipt receipt) {
        return insert(context, id, receipt, null,
                "ON CONFLICT (source, source_account, external_txn_id) WHERE replaces_receipt_id IS NULL DO NOTHING");
    }

    /** 취소된 수납을 대신하는 수납을 저장한다. 취소된 수납을 잠근 뒤에 부른다. */
    void insertReplacement(OperationContext context, ReceiptId id, NewReceipt receipt, ReceiptId cancelled) {
        insert(context, id, receipt, cancelled, "");
    }

    private boolean insert(OperationContext context, ReceiptId id, NewReceipt receipt, ReceiptId replaces, String onConflict) {
        return jdbc.sql("""
                INSERT INTO receipts (id, customer_id, method, source, source_account, external_txn_id, payer_name, proof_ref,
                                      received_at, gross, operation_id, recorded_at, replaces_receipt_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """ + onConflict)
                .params(id.value(), receipt.customerId() == null ? null : receipt.customerId().value(), receipt.method().name(),
                        receipt.source(), receipt.sourceAccount(), receipt.externalTxnId(), receipt.payerName(),
                        receipt.proofRef(), SqlTime.toSql(receipt.receivedAt()), receipt.amount().amount(),
                        context.id().value(), SqlTime.toSql(context.recordedAt()), replaces == null ? null : replaces.value())
                .update() == 1;
    }

    void setCustomer(ReceiptId id, CustomerId customerId) {
        jdbc.sql("UPDATE receipts SET customer_id = ? WHERE id = ?").params(customerId.value(), id.value()).update();
    }

    /** @param reverses 취소면 원래 충당, 아니면 {@code null} */
    void insertAllocation(OperationContext context, AllocationId id, Receipt receipt, ReceivableId receivableId, Money amount,
            AllocationId reverses, String reason, PostingDates dates) {
        jdbc.sql("""
                INSERT INTO allocations (id, receipt_id, receivable_id, customer_id, amount, reverses_allocation_id, reason,
                                         actor_id, operation_id, posting_date, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(id.value(), receipt.id().value(), receivableId.value(), receipt.customerId().value(), amount.amount(),
                        reverses == null ? null : reverses.value(), reason, context.actor().id(), context.id().value(),
                        dates.postingDate(), SqlTime.toSql(context.recordedAt()))
                .update();
    }

    @Override
    public Optional<ConfirmedReturn> findReturn(String source, String externalTxnId) {
        return jdbc.sql("SELECT * FROM receipt_returns WHERE source = ? AND external_txn_id = ?").params(source, externalTxnId)
                .query((row, number) -> {
                    var refund = row.getObject("refund_id", UUID.class);
                    return new ConfirmedReturn(row.getObject("id", UUID.class), new ReceiptId(row.getObject("receipt_id", UUID.class)),
                            ReceiptLedger.ReturnKind.valueOf(row.getString("kind")), Money.won(row.getLong("amount")),
                            refund == null ? null : new RefundId(refund), SqlTime.get(row, "occurred_at"));
                }).optional();
    }

    /** 같은 외부 거래가 있으면 저장하지 않고 {@code false}. */
    boolean insertReturn(OperationContext context, UUID id, ReceiptId receiptId, ReceiptLedger.Return confirmed) {
        return jdbc.sql("""
                INSERT INTO receipt_returns (id, receipt_id, kind, amount, source, external_txn_id, refund_id, operation_id,
                                             occurred_at, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT ON CONSTRAINT uq_return_txn DO NOTHING""")
                .params(id, receiptId.value(), confirmed.kind().name(), confirmed.amount().amount(), confirmed.source(),
                        confirmed.externalTxnId(), confirmed.refundId() == null ? null : confirmed.refundId().value(),
                        context.id().value(), SqlTime.toSql(confirmed.occurredAt()), SqlTime.toSql(context.recordedAt()))
                .update() == 1;
    }

    boolean refundReturned(RefundId refundId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM receipt_returns WHERE refund_id = ?)").param(refundId.value())
                .query(Boolean.class).single();
    }

    /** 이 환불로 묶여 있는 금액. 묶은 금액에서 풀린 금액과 나간 금액을 뺀다. */
    Money reservedFor(ReceiptId receiptId, RefundId refundId) {
        return Money.won(jdbc.sql("""
                SELECT coalesce((SELECT -sum(amount) FROM receipt_movements
                                 WHERE receipt_id = ? AND refund_id = ? AND kind IN ('REFUND_RESERVED', 'REFUND_RELEASED')), 0)
                     - coalesce((SELECT sum(amount) FROM receipt_returns WHERE receipt_id = ? AND refund_id = ?), 0)""")
                .params(receiptId.value(), refundId.value(), receiptId.value(), refundId.value()).query(Long.class).single());
    }

    /** 수납금 변동의 종류. 이름이 그대로 저장된다. */
    enum MovementKind { RECEIVE, ALLOCATE, UNALLOCATE, REFUND_RESERVED, REFUND_RELEASED, RETURN }

    /**
     * 변동의 근거.
     *
     * @param allocationId 충당이나 충당 취소
     * @param returnId     확인된 반환
     * @param refundId     환불
     */
    record MovementSource(AllocationId allocationId, UUID returnId, RefundId refundId) {
        static final MovementSource NONE = new MovementSource(null, null, null);
    }

    /** 저장할 금액을 고치고 그 변동을 기록한다. 둘은 언제나 함께 저장된다. 수납을 잠근 뒤에 부른다. */
    void saveBalance(OperationContext context, Receipt before, Receipt after, MovementKind kind, MovementSource source,
            PostingDates dates) {
        jdbc.sql("UPDATE receipts SET returned = ?, allocated = ?, reserved = ? WHERE id = ?")
                .params(after.returned().amount(), after.allocated().amount(), after.reserved().amount(), after.id().value())
                .update();
        appendMovement(context, after, after.available().minus(before.available()), kind, source, dates);
    }

    /** @param amount 쓸 수 있는 금액이 늘었으면 양수, 줄었으면 음수 */
    void appendMovement(OperationContext context, Receipt after, Money amount, MovementKind kind, MovementSource source,
            PostingDates dates) {
        int seq = jdbc.sql("UPDATE receipts SET last_seq = last_seq + 1 WHERE id = ? RETURNING last_seq")
                .param(after.id().value()).query(Integer.class).single();
        jdbc.sql("""
                INSERT INTO receipt_movements (id, receipt_id, seq, operation_id, kind, amount, available_after, allocation_id,
                                               return_id, refund_id, occurred_on, posting_date, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(UUID.randomUUID(), after.id().value(), seq, context.id().value(), kind.name(), amount.amount(),
                        after.available().amount(), source.allocationId() == null ? null : source.allocationId().value(),
                        source.returnId(), source.refundId() == null ? null : source.refundId().value(), dates.occurredOn(),
                        dates.postingDate(), SqlTime.toSql(context.recordedAt()))
                .update();
    }

    private Optional<Receipt> single(String condition, Object... params) {
        return receipts(condition, params).stream().findFirst();
    }

    private List<Receipt> receipts(String condition, Object... params) {
        return jdbc.sql("SELECT * FROM receipts " + condition).params(params).query((row, number) -> receipt(row)).list();
    }

    private List<Allocation> allocations(String condition, Object... params) {
        return jdbc.sql(SELECT_ALLOCATION + condition).params(params).query((row, number) -> allocation(row)).list();
    }

    private static Receipt receipt(ResultSet row) throws SQLException {
        var customer = row.getObject("customer_id", UUID.class);
        return new Receipt(new ReceiptId(row.getObject("id", UUID.class)), customer == null ? null : new CustomerId(customer),
                NewReceipt.Method.valueOf(row.getString("method")), row.getString("source"), row.getString("source_account"),
                row.getString("external_txn_id"), row.getString("payer_name"), SqlTime.get(row, "received_at"),
                Money.won(row.getLong("gross")), Money.won(row.getLong("returned")), Money.won(row.getLong("allocated")),
                Money.won(row.getLong("reserved")));
    }

    private static Allocation allocation(ResultSet row) throws SQLException {
        var reverses = row.getObject("reverses_allocation_id", UUID.class);
        return new Allocation(new AllocationId(row.getObject("id", UUID.class)),
                new ReceiptId(row.getObject("receipt_id", UUID.class)), new ReceivableId(row.getObject("receivable_id", UUID.class)),
                Money.won(row.getLong("amount")), reverses == null ? null : new AllocationId(reverses),
                Money.won(row.getLong("effective")), row.getString("reason"), row.getString("actor_id"),
                SqlTime.get(row, "recorded_at"));
    }

    private static BusinessException notFound(String message) {
        return new BusinessException(ErrorCode.NOT_FOUND, message);
    }
}
