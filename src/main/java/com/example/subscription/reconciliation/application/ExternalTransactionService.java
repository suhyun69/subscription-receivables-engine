package com.example.subscription.reconciliation.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.collections.application.port.ReceiptQueries.ConfirmedReturn;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.reconciliation.application.ExternalTransaction.NewTransaction;
import com.example.subscription.reconciliation.application.ExternalTransaction.Result;
import com.example.subscription.reconciliation.application.ExternalTransaction.Type;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 외부 거래를 한 건씩 등록하면서 내부의 수납이나 반환 기록과 비교한다(R09-01, Q28). 차이를 찾아도 금액은 고치지 않고 차이 건만 만든다.
 */
@Service
public class ExternalTransactionService {

    private final Operations operations;
    private final ReceiptQueries receipts;
    private final ReconciliationCaseService cases;
    private final JdbcClient jdbc;

    ExternalTransactionService(Operations operations, ReceiptQueries receipts, ReconciliationCaseService cases,
            JdbcClient jdbc) {
        this.operations = operations;
        this.receipts = receipts;
        this.cases = cases;
        this.jdbc = jdbc;
    }

    /** @param created 거짓이면 이미 등록된 거래라 다시 비교하지 않았다 */
    public record Registered(UUID id, boolean created) {
    }

    public record Details(ExternalTransaction transaction, List<ReconciliationCase> cases) {
    }

    /** @param difference 외부 금액 - 내부 금액. 금액 차이가 없으면 {@code null} */
    private record Difference(Set<DifferenceCategory> categories, String internalType, UUID internalId, Money difference,
            String detail) {

        static Difference missing(Money amount, String detail) {
            return new Difference(EnumSet.of(DifferenceCategory.MISSING), null, null, amount, detail);
        }
    }

    private record Comparison(Result result, Optional<Difference> difference) {
    }

    /**
     * 외부 거래를 등록하고 비교한다. 같은 거래를 다시 등록하면 처음 결과를 돌려주고, 내용이 다르면 거부한다.
     *
     * <p>수납은 읽기만 하고, 읽는 값(금액, 입금일)은 저장한 뒤 바뀌지 않으므로 고객을 잠그지 않는다. 고객을 요청에
     * 넣으면 나중에 입금자가 정해졌을 때 같은 요청 번호의 내용이 달라진다.
     */
    public Registered register(NewTransaction given, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        NewTransaction transaction = validated(given);
        var command = new OperationCommand(OperationType.REGISTER_EXTERNAL_TRANSACTION, requestKey, transaction, actor, null,
                BusinessTime.dateOf(transaction.occurredAt()), reason);
        return operations.execute(command, Registered.class, context -> switch (transaction.type()) {
            case PROVIDER_SETTLEMENT, PROVIDER_FEE -> bookSettlement(context, transaction);
            case CARD_PAYMENT, BANK_DEPOSIT -> bookCustomerMoney(context, transaction);
            case REFUND, CHARGEBACK -> save(context, transaction, compared(compareReturn(transaction)));
        });
    }

    /**
     * 정산금과 수수료는 등록만 한다. 수납과 채권은 건드리지 않는다(R09-04). 정산금이 고객의 계좌입금으로 기록돼 있으면
     * 카드 수납과 이중으로 잡힌 것이라 차이 건을 만든다.
     */
    @TlaAction("R09.BookSettlement")
    private Registered bookSettlement(OperationContext context, NewTransaction transaction) {
        var booked = transaction.type() == Type.PROVIDER_FEE ? Optional.<Receipt>empty()
                : receiptOf(transaction).filter(receipt -> receipt.method() != NewReceipt.Method.CARD);
        return save(context, transaction, new Comparison(Result.NOT_CUSTOMER_MONEY, booked.map(receipt ->
                new Difference(EnumSet.of(DifferenceCategory.DUPLICATE), "Receipt", receipt.id().value(), receipt.gross().negate(),
                        "결제사 정산금이 고객의 입금으로 기록돼 있다"))));
    }

    /**
     * 고객이 낸 돈을 수납과 비교한다. 명세의 {@code BookDeposit}에서 수납액을 늘리는 부분은 입금 등록 API가 하고,
     * 여기서는 그 수납이 있어야만 일치로 처리한다.
     */
    @TlaAction("R09.BookDeposit")
    private Registered bookCustomerMoney(OperationContext context, NewTransaction transaction) {
        return save(context, transaction, compared(compare(transaction)));
    }

    private static Comparison compared(Optional<Difference> difference) {
        return new Comparison(difference.isPresent() ? Result.DIFFERENT : Result.MATCHED, difference);
    }

    private Optional<Difference> compare(NewTransaction external) {
        Optional<Receipt> found = receiptOf(external);
        if (found.isEmpty()) {
            return Optional.of(Difference.missing(external.amount(), "외부 거래에 해당하는 수납이 없다"));
        }
        Receipt receipt = found.get();
        return difference(external, "Receipt", receipt.id().value(), receipt.gross(), receipt.receivedAt(),
                receipt.customerId() == null);
    }

    /** 고객에게 돌아간 돈을 내부의 반환 기록과 비교한다. 강제 취소도 카드사가 되찾아 간 돈이라 차지백과 짝이 된다. */
    private Optional<Difference> compareReturn(NewTransaction external) {
        Optional<ConfirmedReturn> found = receipts.findReturn(external.source(), external.externalTxnId())
                .filter(confirmed -> receipts.get(confirmed.receiptId()).sourceAccount().equals(external.account()))
                .filter(confirmed -> (confirmed.kind() == ReturnKind.REFUND) == (external.type() == Type.REFUND));
        if (found.isEmpty()) {
            return Optional.of(Difference.missing(external.amount(), "외부 거래에 해당하는 환불이나 차지백 기록이 없다"));
        }
        ConfirmedReturn confirmed = found.get();
        return difference(external, "ReceiptReturn", confirmed.id(), confirmed.amount(), confirmed.occurredAt(), false);
    }

    private static Optional<Difference> difference(NewTransaction external, String internalType, UUID internalId,
            Money internalAmount, Instant internalTime, boolean customerUnknown) {
        var categories = EnumSet.noneOf(DifferenceCategory.class);
        var details = new ArrayList<String>();
        Money difference = external.amount().minus(internalAmount);
        if (!difference.zero()) {
            categories.add(DifferenceCategory.AMOUNT_MISMATCH);
            details.add("금액: 외부 %d원, 내부 %d원".formatted(external.amount().amount(), internalAmount.amount()));
        }
        var externalDate = BusinessTime.dateOf(external.occurredAt());
        var internalDate = BusinessTime.dateOf(internalTime);
        if (!externalDate.equals(internalDate)) {
            categories.add(DifferenceCategory.TIMING_DIFFERENCE);
            details.add("날짜: 외부 %s, 내부 %s".formatted(externalDate, internalDate));
        }
        if (customerUnknown) {
            categories.add(DifferenceCategory.CUSTOMER_UNMATCHED);
            details.add("입금자를 모르는 수납이다");
        }
        return categories.isEmpty() ? Optional.empty()
                : Optional.of(new Difference(categories, internalType, internalId, difference.zero() ? null : difference,
                        String.join(", ", details)));
    }

    private Optional<Receipt> receiptOf(NewTransaction transaction) {
        return receipts.findByTransaction(transaction.source(), transaction.account(), transaction.externalTxnId());
    }

    private Registered save(OperationContext context, NewTransaction transaction, Comparison comparison) {
        var id = UUID.randomUUID();
        // 같은 거래를 등록하는 중인 거래가 있으면 끝날 때까지 기다린다.
        int inserted = jdbc.sql("""
                INSERT INTO external_transactions (id, source, account, external_txn_id, type, amount, occurred_at, result,
                                                   registered_by, registered_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (source, account, external_txn_id, type) DO NOTHING""")
                .params(id, transaction.source(), transaction.account(), transaction.externalTxnId(),
                        transaction.type().name(), transaction.amount().amount(), SqlTime.toSql(transaction.occurredAt()),
                        comparison.result().name(), context.actor().id(),
                        SqlTime.toSql(context.recordedAt()))
                .update();
        if (inserted == 0) {
            return repeated(context, transaction);
        }
        context.audit(new AuditEntry("EXTERNAL_TRANSACTION_REGISTERED", "ExternalTransaction", id, null, find(id),
                context.occurredOn()));
        comparison.difference().ifPresent(found -> cases.open(context, id, found.categories(),
                found.internalType(), found.internalId(), found.difference(), found.detail()));
        return new Registered(id, true);
    }

    private Registered repeated(OperationContext context, NewTransaction transaction) {
        ExternalTransaction existing = jdbc.sql("""
                SELECT * FROM external_transactions
                WHERE source = ? AND account = ? AND external_txn_id = ? AND type = ?""")
                .params(transaction.source(), transaction.account(), transaction.externalTxnId(), transaction.type().name())
                .query(ExternalTransactionService::read).single();
        if (!existing.content().equals(transaction)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "같은 외부 거래가 다른 내용으로 등록돼 있다");
        }
        // 이력이 없는 거래는 저장되지 않는다. 반복해서 등록한 사실만 남긴다.
        context.audit(new AuditEntry("EXTERNAL_TRANSACTION_REPEATED", "ExternalTransaction", existing.id(), existing,
                existing, context.occurredOn()));
        return new Registered(existing.id(), false);
    }

    public Details details(UUID id, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        return new Details(find(id), cases.ofExternalTransaction(id));
    }

    @TlaVariable("R09.booked")
    private ExternalTransaction find(UUID id) {
        return jdbc.sql("SELECT * FROM external_transactions WHERE id = ?").param(id)
                .query(ExternalTransactionService::read).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "외부 거래를 찾을 수 없다"));
    }

    private static ExternalTransaction read(ResultSet row, int n) throws SQLException {
        return new ExternalTransaction(row.getObject("id", UUID.class),
                new NewTransaction(row.getString("source"), row.getString("account"), row.getString("external_txn_id"),
                        Type.valueOf(row.getString("type")), Money.won(row.getLong("amount")), SqlTime.get(row, "occurred_at")),
                Result.valueOf(row.getString("result")), row.getString("registered_by"),
                SqlTime.get(row, "registered_at"));
    }

    /** 필요한 값이 있는지 확인하고, 시각을 DB가 저장하는 마이크로초까지로 맞춘다. */
    private static NewTransaction validated(NewTransaction given) {
        if (blank(given.source()) || blank(given.account()) || blank(given.externalTxnId()) || given.type() == null
                || given.occurredAt() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "출처, 계좌, 거래 번호, 유형, 일어난 시각을 모두 적어야 한다");
        }
        if (given.amount() == null || !given.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "금액은 0보다 커야 한다");
        }
        return new NewTransaction(given.source(), given.account(), given.externalTxnId(), given.type(), given.amount(),
                given.occurredAt().truncatedTo(ChronoUnit.MICROS));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
