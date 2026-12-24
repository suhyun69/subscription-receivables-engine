package com.example.subscription.receivables.ledger;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.AllocationId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class DatabaseReceivableQueries implements ReceivableQueries {

    private final JdbcClient jdbc;
    private final Operations operations;

    DatabaseReceivableQueries(JdbcClient jdbc, Operations operations) {
        this.jdbc = jdbc;
        this.operations = operations;
    }

    @Override
    @TlaVariable("R08.bal")
    public Receivable get(ReceivableId id) {
        return find("WHERE id = ?", id.value()).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "채권을 찾을 수 없다: " + id));
    }

    @Override
    public boolean exists(ReceivableId id) {
        return !find("WHERE id = ?", id.value()).isEmpty();
    }

    @Override
    public Optional<Receivable> findByCycle(CycleId cycleId) {
        return find("WHERE cycle_id = ?", cycleId.value()).stream().findFirst();
    }

    @Override
    public List<Receivable> outstandingOf(CustomerId customerId) {
        return find("WHERE customer_id = ? AND balance > 0 ORDER BY due_date, opened_at, id", customerId.value());
    }

    @Override
    public Money outstandingTotal(SubscriptionId subscriptionId) {
        return Money.won(jdbc.sql("SELECT coalesce(sum(balance), 0)::bigint FROM receivables WHERE subscription_id = ?")
                .param(subscriptionId.value()).query(Long.class).single());
    }

    @Override
    @TlaVariable("R08.rows")
    public List<Movement> movements(ReceivableId id) {
        return jdbc.sql("SELECT * FROM receivable_movements WHERE receivable_id = ? ORDER BY seq")
                .param(id.value()).query(DatabaseReceivableQueries::movement).list();
    }

    @Override
    public Money balanceAsOf(ReceivableId id, LocalDate asOf, Instant knownAt) {
        return breakdownAsOf(id, asOf, knownAt).balance();
    }

    /**
     * 기준일의 금액을 종류별로 나눈 것(R08-01, R08-03). 모두 기록의 합이다.
     *
     * @param original   최초 발생액
     * @param added      추가 청구액. 재발행을 포함하고 취소한 추가 청구를 뺀다
     * @param reduced    차감액. 청구 취소를 포함하고 취소한 차감을 뺀다
     * @param allocated  유효 충당액
     * @param writtenOff 상각액
     * @param balance    미수잔액
     */
    record Breakdown(Money original, Money added, Money reduced, Money allocated, Money writtenOff, Money balance) {
    }

    Breakdown breakdownAsOf(ReceivableId id, LocalDate asOf, Instant knownAt) {
        operations.awaitInProgress(get(id).customerId());
        // 드라이버는 나노초를 반올림한다. 그날의 끝이 다음 날 0시가 되지 않게 버린다.
        var known = SqlTime.toSql(knownAt.truncatedTo(ChronoUnit.MICROS));
        return jdbc.sql("""
                SELECT coalesce(sum(amount) FILTER (WHERE kind = 'ORIGIN'), 0)::bigint AS original,
                       coalesce(sum(amount) FILTER (WHERE kind IN ('ADD_CHARGE', 'REISSUE_CHARGE', 'REVERSE_ADD_CHARGE')), 0)::bigint AS added,
                       coalesce(-sum(amount) FILTER (WHERE kind IN ('CREDIT', 'VOID', 'REVERSE_CREDIT')), 0)::bigint AS reduced,
                       coalesce(-sum(amount) FILTER (WHERE kind IN ('ALLOCATE', 'UNALLOCATE')), 0)::bigint AS allocated,
                       coalesce(-sum(amount) FILTER (WHERE kind IN ('WRITE_OFF', 'REVERSE_WRITE_OFF')), 0)::bigint AS written_off,
                       coalesce(sum(amount), 0)::bigint AS balance
                FROM receivable_movements WHERE receivable_id = ? AND posting_date <= ? AND recorded_at <= ?""")
                .params(id.value(), asOf, known)
                .query((row, n) -> new Breakdown(money(row, "original"), money(row, "added"), money(row, "reduced"),
                        money(row, "allocated"), money(row, "written_off"), money(row, "balance")))
                .single();
    }

    /** {@link #breakdownAsOf}가 더하는 기록. */
    List<Movement> movementsAsOf(ReceivableId id, LocalDate asOf, Instant knownAt) {
        operations.awaitInProgress(get(id).customerId());
        return movements(id).stream()
                .filter(movement -> !movement.postingDate().isAfter(asOf) && !movement.recordedAt().isAfter(knownAt)).toList();
    }

    private List<Receivable> find(String condition, Object param) {
        return jdbc.sql("SELECT * FROM receivables " + condition).param(param)
                .query(DatabaseReceivableQueries::receivable).list();
    }

    private static Receivable receivable(ResultSet row, int n) throws SQLException {
        return new Receivable(new ReceivableId(uuid(row, "id")), new CycleId(uuid(row, "cycle_id")),
                new SubscriptionId(uuid(row, "subscription_id")), new CustomerId(uuid(row, "customer_id")),
                row.getObject("due_date", LocalDate.class), row.getBoolean("zero_charge"), row.getBoolean("disputed"),
                money(row, "principal"), money(row, "allocated"), money(row, "written_off"), money(row, "balance"));
    }

    private static Movement movement(ResultSet row, int n) throws SQLException {
        UUID invoice = uuid(row, "invoice_id");
        UUID allocation = uuid(row, "allocation_id");
        UUID reverses = uuid(row, "reverses_movement_id");
        return new Movement(new MovementId(uuid(row, "id")), new ReceivableId(uuid(row, "receivable_id")),
                row.getInt("seq"), new OperationId(uuid(row, "operation_id")), MovementKind.valueOf(row.getString("kind")),
                money(row, "amount"), money(row, "balance_after"), invoice == null ? null : new InvoiceId(invoice),
                allocation == null ? null : new AllocationId(allocation), reverses == null ? null : new MovementId(reverses),
                row.getString("reason"), row.getObject("occurred_on", LocalDate.class),
                row.getObject("posting_date", LocalDate.class), SqlTime.get(row, "recorded_at"));
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return row.getObject(column, UUID.class);
    }

    private static Money money(ResultSet row, String column) throws SQLException {
        return Money.won(row.getLong(column));
    }
}
