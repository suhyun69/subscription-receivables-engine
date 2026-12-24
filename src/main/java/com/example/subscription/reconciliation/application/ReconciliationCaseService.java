package com.example.subscription.reconciliation.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.reconciliation.application.ReconciliationCase.Status;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 차이 건의 등록, 조사, 종료(R09-02, R09-03). 금액은 고치지 않는다. 정정은 수납·충당·조정의 API로 하고 여기에는
 * 무엇을 했는지 적는다. 바뀔 때마다 앞뒤 내용이 변경 이력에 남아 종료한 뒤에도 조사 과정을 볼 수 있다.
 */
@Service
public class ReconciliationCaseService implements ReconciliationCases {

    private static final int PAGE_SIZE = 100;

    private final Operations operations;
    private final ReceiptQueries receipts;
    private final JdbcClient jdbc;

    ReconciliationCaseService(Operations operations, ReceiptQueries receipts, JdbcClient jdbc) {
        this.operations = operations;
        this.receipts = receipts;
        this.jdbc = jdbc;
    }

    @Override
    public CaseId open(OperationContext context, Set<DifferenceCategory> categories, String internalType, UUID internalId,
            Money amountDifference, String detail) {
        return open(context, null, categories, internalType, internalId, amountDifference, detail);
    }

    CaseId open(OperationContext context, UUID externalTransactionId, Set<DifferenceCategory> categories,
            String internalType, UUID internalId, Money amountDifference, String detail) {
        requireCategories(categories);
        requireText(detail, "차이의 내용");
        var id = CaseId.newId();
        jdbc.sql("""
                INSERT INTO reconciliation_cases (id, categories, external_transaction_id, internal_type, internal_id,
                                                  amount_difference, detail, status, opened_at)
                VALUES (?, string_to_array(?, ','), ?, ?, ?, ?, ?, 'OPEN', ?)""")
                .params(id.value(), join(categories), externalTransactionId, internalType, internalId,
                        amountDifference == null ? null : amountDifference.amount(), detail,
                        SqlTime.toSql(context.recordedAt()))
                .update();
        audit(context, "CASE_OPENED", null, find(id, ""));
        return id;
    }

    /** 담당자를 정하거나 바꾼다. */
    public ReconciliationCase assign(CaseId id, String owner, String reason, String requestKey, Actor actor) {
        requireText(owner, "담당자");
        record Request(String action, CaseId caseId, String owner) {
        }
        return change("CASE_ASSIGNED", id, new Request("assign", id, owner), reason, requestKey, actor,
                before -> with(before, before.categories(), before.status(), owner, before.cause(), before.resolution()));
    }

    /**
     * 조사한 내용을 적는다. {@code null}인 값은 그대로 둔다.
     *
     * @param categories 조사해 보니 유형이 달랐으면 새 유형 전부
     */
    public ReconciliationCase investigate(CaseId id, List<DifferenceCategory> categories, String cause, String resolution,
            String reason, String requestKey, Actor actor) {
        if (categories != null) {
            requireCategories(categories);
        }
        record Request(String action, CaseId caseId, List<DifferenceCategory> categories, String cause, String resolution) {
        }
        return change("CASE_INVESTIGATED", id, new Request("investigate", id, categories, cause, resolution), reason,
                requestKey, actor, before -> {
                    requireOwner(before);
                    return with(before, categories == null ? before.categories() : sorted(categories).toList(),
                            Status.INVESTIGATING, before.owner(), keep(cause, before.cause()),
                            keep(resolution, before.resolution()));
                });
    }

    /**
     * 조사한 차이를 끝낸다. 담당자, 원인, 조치 내역이 있어야 한다(R09-03). 카드 결제가 누락된 차이는 그 결제의 수납도 있어야
     * 한다(Q48). 끝낸 건은 다시 바꾸지 않는다.
     */
    public ReconciliationCase close(CaseId id, String cause, String resolution, String reason, String requestKey, Actor actor) {
        record Request(String action, CaseId caseId, String cause, String resolution) {
        }
        return change("CASE_CLOSED", id, new Request("close", id, cause, resolution), reason, requestKey, actor, before -> {
            requireOwner(before);
            if (before.status() != Status.INVESTIGATING) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "조사를 시작한 차이만 종료할 수 있다");
            }
            var after = with(before, before.categories(), Status.CLOSED, before.owner(), keep(cause, before.cause()),
                    keep(resolution, before.resolution()));
            requireText(after.cause(), "원인");
            requireText(after.resolution(), "조치 내역");
            requireRegistered(before);
            return after;
        });
    }

    public ReconciliationCase get(CaseId id, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        return find(id, "");
    }

    /**
     * 오래된 것부터 한 쪽씩 돌려준다.
     *
     * @param status {@code null}이면 끝나지 않은 것 전부
     * @param owner  {@code null}이면 모든 담당자
     * @param after  앞 쪽의 마지막 건. 처음이면 {@code null}
     */
    public List<ReconciliationCase> list(Status status, String owner, CaseId after, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        return jdbc.sql("""
                SELECT * FROM reconciliation_cases c
                WHERE (c.status = :status OR (:status::text IS NULL AND c.status <> 'CLOSED'))
                  AND (:owner::text IS NULL OR c.owner = :owner)
                  AND (:after::uuid IS NULL OR (c.opened_at, c.id) >
                       (SELECT p.opened_at, p.id FROM reconciliation_cases p WHERE p.id = :after))
                ORDER BY c.opened_at, c.id LIMIT :size""")
                .param("status", status == null ? null : status.name()).param("owner", owner)
                .param("after", after == null ? null : after.value()).param("size", PAGE_SIZE)
                .query(ReconciliationCaseService::read).list();
    }

    List<ReconciliationCase> ofExternalTransaction(UUID externalTransactionId) {
        return jdbc.sql("SELECT * FROM reconciliation_cases WHERE external_transaction_id = ? ORDER BY opened_at, id")
                .param(externalTransactionId).query(ReconciliationCaseService::read).list();
    }

    /** 외부에는 있는데 내부에 없다고 확인됐고 아직 처리하지 않은 차이의 수. 카드 결제의 누락은 조사하며 유형을 바꿔도 센다. */
    long countUnresolvedMissing() {
        return jdbc.sql("""
                SELECT count(*) FROM reconciliation_cases c LEFT JOIN external_transactions t ON t.id = c.external_transaction_id
                WHERE c.status <> 'CLOSED'
                  AND ('MISSING' = ANY (c.categories) OR (t.type = 'CARD_PAYMENT' AND c.internal_id IS NULL))""")
                .query(Long.class).single();
    }

    private ReconciliationCase change(String action, CaseId id, Object request, String reason, String requestKey,
            Actor actor, UnaryOperator<ReconciliationCase> change) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        var command = new OperationCommand(OperationType.MANAGE_RECONCILIATION_CASE, requestKey, request, actor, null, null,
                reason);
        return operations.execute(command, ReconciliationCase.class, context -> {
            ReconciliationCase before = find(id, "FOR UPDATE");
            if (before.status() == Status.CLOSED) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이미 종료한 차이다");
            }
            ReconciliationCase after = change.apply(before);
            jdbc.sql("""
                    UPDATE reconciliation_cases SET categories = string_to_array(?, ','), status = ?, owner = ?, cause = ?,
                        resolution = ?, closed_at = ? WHERE id = ?""")
                    .params(join(after.categories()), after.status().name(), after.owner(), after.cause(), after.resolution(),
                            after.status() == Status.CLOSED ? SqlTime.toSql(context.recordedAt()) : null, id.value())
                    .update();
            ReconciliationCase saved = find(id, "");
            audit(context, action, before, saved);
            return saved;
        });
    }

    private ReconciliationCase find(CaseId id, String lock) {
        return jdbc.sql("SELECT * FROM reconciliation_cases WHERE id = ? " + lock).param(id.value())
                .query(ReconciliationCaseService::read).optional()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "차이 건을 찾을 수 없다"));
    }

    private static void audit(OperationContext context, String action, ReconciliationCase before, ReconciliationCase after) {
        context.audit(new AuditEntry(action, "ReconciliationCase", after.id().value(), before, after, context.today()));
    }

    private static ReconciliationCase read(ResultSet row, int n) throws SQLException {
        Long difference = row.getObject("amount_difference", Long.class);
        return new ReconciliationCase(new CaseId(row.getObject("id", UUID.class)),
                Arrays.stream((String[]) row.getArray("categories").getArray()).map(DifferenceCategory::valueOf).toList(),
                row.getObject("external_transaction_id", UUID.class), row.getString("internal_type"),
                row.getObject("internal_id", UUID.class), difference == null ? null : Money.won(difference),
                row.getString("detail"), Status.valueOf(row.getString("status")), row.getString("owner"),
                row.getString("cause"), row.getString("resolution"), SqlTime.get(row, "opened_at"),
                SqlTime.get(row, "closed_at"));
    }

    private static ReconciliationCase with(ReconciliationCase before, List<DifferenceCategory> categories, Status status,
            String owner, String cause, String resolution) {
        return new ReconciliationCase(before.id(), categories, before.externalTransactionId(), before.internalType(),
                before.internalId(), before.amountDifference(), before.detail(), status, owner, cause, resolution,
                before.openedAt(), before.closedAt());
    }

    private static String keep(String given, String stored) {
        return given == null || given.isBlank() ? stored : given;
    }

    private static Stream<DifferenceCategory> sorted(Collection<DifferenceCategory> categories) {
        return categories.stream().distinct().sorted();
    }

    private static String join(Collection<DifferenceCategory> categories) {
        return sorted(categories).map(Enum::name).collect(Collectors.joining(","));
    }

    private static void requireCategories(Collection<DifferenceCategory> categories) {
        if (categories == null || categories.isEmpty() || categories.stream().anyMatch(Objects::isNull)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "차이에는 유형이 하나 이상 있어야 한다");
        }
    }

    private static void requireOwner(ReconciliationCase found) {
        if (found.owner() == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "담당자를 먼저 정해야 한다");
        }
    }

    /**
     * 카드 결제가 내부에 없던 차이면 그 거래의 수납이 등록됐는지 확인한다(Q48). 등록하지 않고 끝내면 복원 뒤에 이미 받은 돈을 다시
     * 결제할 수 있다. 조사하면서 유형을 바꿔도 처음에 수납이 없던 것은 그대로이므로 유형으로 판단하지 않는다.
     */
    private void requireRegistered(ReconciliationCase found) {
        if (found.externalTransactionId() == null || found.internalId() != null) {
            return;
        }
        record Transaction(String type, String source, String account, String externalTxnId) {
        }
        var transaction = jdbc.sql("SELECT type, source, account, external_txn_id FROM external_transactions WHERE id = ?")
                .param(found.externalTransactionId()).query(Transaction.class).single();
        if (transaction.type().equals(ExternalTransaction.Type.CARD_PAYMENT.name()) && receipts.findByTransaction(
                transaction.source(), transaction.account(), transaction.externalTxnId()).isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "누락된 카드 결제를 수납으로 등록해야 종료할 수 있다");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, name + "을(를) 적어야 한다");
        }
    }
}
