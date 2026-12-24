package com.example.subscription.receivables.ledger;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.TreeMap;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.PostingDates;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.PostingCalendar;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 고객 락을 잡은 거래 안에서만 쓰므로, 여기서 읽은 잔액은 저장할 때까지 바뀌지 않는다.
 * 부르는 쪽이 빠뜨려도 변경 전후 값이 남도록 모든 변경의 이력을 여기서 남긴다.
 */
@Component
class DatabaseReceivableLedger implements ReceivableLedger {

    private static final String ENTITY = "Receivable";

    private final JdbcClient jdbc;
    private final DatabaseReceivableQueries queries;
    private final PostingCalendar calendar;

    DatabaseReceivableLedger(JdbcClient jdbc, DatabaseReceivableQueries queries, PostingCalendar calendar) {
        this.jdbc = jdbc;
        this.queries = queries;
        this.calendar = calendar;
    }

    @Override
    public ReceivableId open(OperationContext context, CycleId cycleId, SubscriptionId subscriptionId,
            CustomerId customerId, LocalDate dueDate, boolean zeroCharge) {
        context.requireCustomer(customerId);
        var id = ReceivableId.newId();
        jdbc.sql("""
                INSERT INTO receivables (id, cycle_id, subscription_id, customer_id, due_date, zero_charge, opened_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""")
                .params(id.value(), cycleId.value(), subscriptionId.value(), customerId.value(), dueDate, zeroCharge,
                        SqlTime.toSql(context.recordedAt()))
                .update();
        context.audit(new AuditEntry("RECEIVABLE_OPENED", ENTITY, id.value(), null, queries.get(id), context.today()));
        return id;
    }

    @Override
    @TlaAction("R08.Post")
    public Movement post(OperationContext context, ReceivableId id, NewMovement movement) {
        Receivable before = queries.get(id);
        context.requireCustomer(before.customerId());
        requireWithinOriginal(id, movement);
        MovementKind kind = movement.kind();
        Money signed = kind.balanceSign() > 0 ? movement.amount() : movement.amount().negate();
        PostingDates dates = movement.dates() == null ? PostingDates.of(context) : movement.dates();
        Receivable after = apply(before, kind, signed);
        int seq = jdbc.sql("SELECT last_seq + 1 FROM receivables WHERE id = ?").param(id.value())
                .query(Integer.class).single();

        var saved = new Movement(MovementId.newId(), id, seq, context.id(), kind, signed, after.balance(),
                movement.invoiceId(), movement.allocationId(), movement.reverses(), context.reason(),
                dates.occurredOn(), dates.postingDate(), context.recordedAt());
        jdbc.sql("""
                INSERT INTO receivable_movements (id, receivable_id, seq, operation_id, kind, amount, balance_after,
                                                  invoice_id, allocation_id, reverses_movement_id, reason, occurred_on,
                                                  posting_date, recorded_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(saved.id().value(), id.value(), seq, saved.operationId().value(), kind.name(), signed.amount(),
                        saved.balanceAfter().amount(),
                        saved.invoiceId() == null ? null : saved.invoiceId().value(),
                        saved.allocationId() == null ? null : saved.allocationId().value(),
                        saved.reverses() == null ? null : saved.reverses().value(),
                        saved.reason(), saved.occurredOn(), saved.postingDate(), SqlTime.toSql(saved.recordedAt()))
                .update();
        jdbc.sql("""
                UPDATE receivables SET principal = ?, allocated = ?, written_off = ?, balance = ?, last_seq = ?,
                    last_movement_at = ? WHERE id = ?""")
                .params(after.principal().amount(), after.allocated().amount(), after.writtenOff().amount(),
                        after.balance().amount(), seq, SqlTime.toSql(context.recordedAt()), id.value())
                .update();

        context.audit(new AuditEntry("RECEIVABLE_" + kind, ENTITY, id.value(), before, after, dates.postingDate()));
        context.beforeSave(new SettlementCheck(id), () -> announce(context, before, seq == 1));
        return saved;
    }

    @Override
    public PostingDates allocationDates(OperationContext context, ReceivableId id, Money amount, LocalDate receivedOn) {
        context.requireCustomer(queries.get(id).customerId());
        LocalDate today = context.today();
        var changes = new TreeMap<LocalDate, Money>();
        for (Movement movement : queries.movements(id)) {
            if (!movement.postingDate().isAfter(today)) {
                changes.merge(movement.postingDate(), movement.amount(), Money::plus);
            }
        }
        // 잔액은 귀속된 기록이 있는 날에만 바뀐다. 오늘부터 거슬러 올라가며 잔액이 모자란 날을 만나면 그 다음 날부터다.
        LocalDate first = today;
        Money balance = changes.values().stream().reduce(Money.ZERO, Money::plus);
        for (var change : changes.descendingMap().entrySet()) {
            if (balance.compareTo(amount) < 0) {
                break;
            }
            first = change.getKey();
            balance = balance.minus(change.getValue());
        }
        LocalDate from = receivedOn.isAfter(today) ? today : receivedOn;
        LocalDate due = first.isAfter(from) ? first : from;
        return new PostingDates(due, calendar.lockPostingDate(due));
    }

    @Override
    public void extendDueDate(OperationContext context, ReceivableId id, LocalDate dueDate) {
        Receivable before = queries.get(id);
        context.requireCustomer(before.customerId());
        if (before.balance().positive()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "미수가 남은 채권의 납부기한은 늦출 수 없다");
        }
        if (dueDate.isBefore(before.dueDate())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "납부기한은 앞당길 수 없다: " + dueDate);
        }
        if (dueDate.equals(before.dueDate())) {
            return;
        }
        jdbc.sql("UPDATE receivables SET due_date = ? WHERE id = ?").params(dueDate, id.value()).update();
        context.audit(new AuditEntry("RECEIVABLE_DUE_DATE_EXTENDED", ENTITY, id.value(), before, queries.get(id),
                context.today()));
    }

    @Override
    public void setDisputed(OperationContext context, ReceivableId id, boolean disputed) {
        Receivable before = queries.get(id);
        context.requireCustomer(before.customerId());
        if (before.disputed() == disputed) {
            throw new BusinessException(ErrorCode.INVALID_STATE, disputed ? "이미 이의 제기 중인 채권이다" : "이의 제기 중인 채권이 아니다");
        }
        jdbc.sql("UPDATE receivables SET disputed = ? WHERE id = ?").params(disputed, id.value()).update();
        context.audit(new AuditEntry(disputed ? "RECEIVABLE_DISPUTED" : "RECEIVABLE_DISPUTE_RESOLVED", ENTITY, id.value(),
                before, queries.get(id), context.today()));
    }

    private static Receivable apply(Receivable before, MovementKind kind, Money signed) {
        Money principal = before.principal();
        Money allocated = before.allocated();
        Money writtenOff = before.writtenOff();
        // 충당과 상각은 늘어날수록 미수잔액이 준다.
        switch (kind.part()) {
            case PRINCIPAL -> principal = principal.plus(signed);
            case ALLOCATED -> allocated = allocated.minus(signed);
            case WRITTEN_OFF -> writtenOff = writtenOff.minus(signed);
        }
        Money balance = principal.minus(allocated).minus(writtenOff);
        if (principal.negative() || allocated.negative() || writtenOff.negative() || balance.negative()) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED,
                    "채권 금액이 0보다 작아진다: " + before.observedState() + ", " + kind + " " + signed.amount());
        }
        return new Receivable(before.id(), before.cycleId(), before.subscriptionId(), before.customerId(),
                before.dueDate(), before.zeroCharge(), before.disputed(), principal, allocated, writtenOff, balance);
    }

    /** 정정은 같은 채권의 원래 거래를 가리키고, 누계가 원래 금액을 넘지 않는다(R07-06). */
    private void requireWithinOriginal(ReceivableId id, NewMovement movement) {
        MovementKind reversed = switch (movement.kind()) {
            case REVERSE_CREDIT -> MovementKind.CREDIT;
            case REVERSE_ADD_CHARGE -> MovementKind.ADD_CHARGE;
            case REVERSE_WRITE_OFF -> MovementKind.WRITE_OFF;
            // 충당 취소의 누계는 충당 기록을 가진 collections가 확인한다.
            default -> null;
        };
        if (reversed == null && movement.reverses() == null) {
            return;
        }
        if (reversed == null || movement.reverses() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "정정 거래만 원래 거래를 가리킨다: " + movement.kind());
        }
        long original = jdbc.sql("SELECT abs(amount) FROM receivable_movements WHERE id = ? AND receivable_id = ? AND kind = ?")
                .params(movement.reverses().value(), id.value(), reversed.name()).query(Long.class).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_REQUEST,
                        "이 채권에 정정할 " + reversed + " 거래가 없다: " + movement.reverses()));
        long corrected = jdbc.sql("""
                SELECT coalesce(sum(abs(amount)), 0)::bigint FROM receivable_movements WHERE reverses_movement_id = ?""")
                .param(movement.reverses().value()).query(Long.class).single();
        if (movement.amount().amount() > original - corrected) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "정정액의 누계가 원래 금액을 넘는다: " + movement.reverses());
        }
    }

    /** 거래마다 채권 하나에 한 번만 확인한다. */
    private record SettlementCheck(ReceivableId id) {
    }

    /**
     * @param before 이 거래가 처음 기록하기 전의 채권
     * @param opened 이 거래에서 처음 생긴 채권인가. 잔액이 다시 생긴 것이 아니므로 재개로 알리지 않는다
     */
    private void announce(OperationContext context, Receivable before, boolean opened) {
        Receivable after = queries.get(before.id());
        Money outstanding = opened ? after.principal() : before.balance();
        if (outstanding.positive() && after.balance().zero()) {
            publish(context, EventType.RECEIVABLE_SETTLED, after, outstanding);
        } else if (!opened && before.balance().zero() && after.balance().positive()) {
            publish(context, EventType.RECEIVABLE_REOPENED, after, after.balance());
        }
    }

    private static void publish(OperationContext context, EventType type, Receivable after, Money amount) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("customerId", after.customerId().toString());
        payload.put("cycleId", after.cycleId().toString());
        payload.put("amountMinor", amount.amount());
        payload.put("balanceMinor", after.balance().amount());
        payload.put("currency", "KRW");
        if (type == EventType.RECEIVABLE_SETTLED) {
            // 완납과, 취소나 상각으로 끝난 것을 받는 쪽이 구분한다.
            payload.put("closureReason", after.state().name());
        }
        var event = new DomainEvent(type, after.id().value(), payload);
        // 상각은 내부 처리다. 고객이 갚을 돈이 없어졌다고 오해하지 않게 안내하지 않는다(Q40).
        context.publish(after.state() == CollectionState.CLOSED_WRITTEN_OFF ? event.withoutCustomerNotice() : event);
    }
}
