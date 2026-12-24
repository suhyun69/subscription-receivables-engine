package com.example.subscription.finance.approval;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.OperationId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.Approvals;
import com.example.subscription.finance.application.port.ApprovedAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.operation.OperationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 승인. 모든 처리가 고객 락 아래에서 승인 상태와 근거를 다시 읽는다. */
@Service
class ApprovalService implements Approvals {

    private final OperationRunner operations;
    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Map<ApprovalType, ApprovedAction<?>> actions = new EnumMap<>(ApprovalType.class);

    ApprovalService(OperationRunner operations, JdbcClient jdbc, JsonMapper json, List<ApprovedAction<?>> actions) {
        this.operations = operations;
        this.jdbc = jdbc;
        this.json = json;
        for (ApprovedAction<?> action : actions) {
            if (this.actions.put(action.type(), action) != null) {
                throw new IllegalStateException("승인 거래의 구현이 둘이다: " + action.type());
            }
        }
    }

    @Override
    public Approval request(ApprovalType type, CustomerId customerId, UUID targetId, Object proposal, String reason,
            String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        requireReason(reason);
        record Request(ApprovalType type, UUID targetId, Object proposal) {
        }
        var command = new OperationCommand(OperationType.REQUEST_APPROVAL, requestKey,
                new Request(type, targetId, proposal), actor, customerId, null, reason);
        return operations.execute(command, Approval.class, context -> {
            JsonNode content = json.valueToTree(proposal);
            var id = ApprovalId.newId();
            jdbc.sql("""
                    INSERT INTO approval_requests (id, type, customer_id, target_id, proposal, observed_state, reason,
                                                   status, requested_by, requested_at)
                    VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, 'PENDING', ?, ?)""")
                    .params(id.value(), type.name(), customerId.value(), targetId, json.writeValueAsString(content),
                            validatedState(action(type), context, content), reason, actor.id(),
                            SqlTime.toSql(context.recordedAt()))
                    .update();
            Approval created = get(id);
            context.audit(new AuditEntry("APPROVAL_REQUESTED", "Approval", id.value(), null, created, context.today()));
            return created;
        });
    }

    @Override
    @TlaAction({"R07.Approve", "R07.Stale"})
    public Approval approve(ApprovalId id, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.APPROVER);
        return change(id, OperationType.DECIDE_APPROVAL, "approve", reason, requestKey, actor, (context, locked) -> {
            locked.require(ApprovalStatus.PENDING);
            requireNotRequester(locked.approval(), actor);
            if (!fresh(locked)) {
                return markStale(context, locked);
            }
            return decide(context, locked, ApprovalStatus.APPROVED, reason);
        });
    }

    @Override
    public Approval reject(ApprovalId id, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.APPROVER);
        requireReason(reason);
        return change(id, OperationType.DECIDE_APPROVAL, "reject", reason, requestKey, actor, (context, locked) -> {
            locked.require(ApprovalStatus.PENDING);
            requireNotRequester(locked.approval(), actor);
            return decide(context, locked, ApprovalStatus.REJECTED, reason);
        });
    }

    @Override
    public Approval cancel(ApprovalId id, String requestKey, Actor actor) {
        return change(id, OperationType.DECIDE_APPROVAL, "cancel", null, requestKey, actor, (context, locked) -> {
            if (!locked.approval().requestedBy().equals(actor.id())) {
                throw new BusinessException(ErrorCode.FORBIDDEN, "요청한 사람만 거둘 수 있다");
            }
            locked.require(ApprovalStatus.PENDING);
            return save(context, locked, "APPROVAL_CANCELLED",
                    "UPDATE approval_requests SET status = 'CANCELLED' WHERE id = ?", id.value());
        });
    }

    @Override
    @TlaAction({"R07.Done", "R07.Stale"})
    public Approval execute(ApprovalId id, String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR, Role.APPROVER);
        // 거래의 사유는 승인받은 사유다.
        return change(id, OperationType.EXECUTE_APPROVAL, "execute", get(id).reason(), requestKey, actor, (context, locked) -> {
            locked.require(ApprovalStatus.APPROVED);
            if (!fresh(locked)) {
                return markStale(context, locked);
            }
            run(action(locked.approval().type()), context, locked.approval().proposal());
            return save(context, locked, "APPROVAL_EXECUTED",
                    "UPDATE approval_requests SET status = 'EXECUTED', executed_operation_id = ? WHERE id = ?",
                    context.id().value(), id.value());
        });
    }

    @Override
    public Approval get(ApprovalId id) {
        return find("WHERE id = ?", Locked::approval, id.value()).stream().findFirst().orElseThrow(ApprovalService::notFound);
    }

    @Override
    public List<Approval> findByStatus(ApprovalStatus status, int limit) {
        return find("WHERE status = ? ORDER BY requested_at, id LIMIT ?", Locked::approval, status.name(), limit);
    }

    /** 잠근 승인과, 요청할 때 본 근거. */
    private record Locked(Approval approval, String observedState) {

        void require(ApprovalStatus expected) {
            if (approval.status() != expected) {
                var code = expected == ApprovalStatus.APPROVED ? ErrorCode.NOT_APPROVED : ErrorCode.INVALID_STATE;
                throw new BusinessException(code, "지금은 처리할 수 없는 승인이다: " + approval.status());
            }
        }
    }

    private interface Change {
        Approval apply(OperationContext context, Locked locked);
    }

    private Approval change(ApprovalId id, OperationType type, String decision, String reason, String requestKey,
            Actor actor, Change change) {
        record Decision(ApprovalId id, String decision) {
        }
        var command = new OperationCommand(type, requestKey, new Decision(id, decision), actor, get(id).customerId(), null, reason);
        return operations.execute(command, id, Approval.class, context -> {
            // 고객 락을 잡은 뒤에 다시 읽는다.
            Locked locked = find("WHERE id = ? FOR UPDATE", Function.identity(), id.value()).getFirst();
            return change.apply(context, locked);
        });
    }

    private Approval decide(OperationContext context, Locked locked, ApprovalStatus status, String reason) {
        return save(context, locked, "APPROVAL_" + status,
                "UPDATE approval_requests SET status = ?, decided_by = ?, decided_at = ?, decision_reason = ? WHERE id = ?",
                status.name(), context.actor().id(), SqlTime.toSql(context.recordedAt()), reason,
                locked.approval().id().value());
    }

    /** 예외를 던지면 상태가 저장되지 않으므로 결과로 알린다. */
    private Approval markStale(OperationContext context, Locked locked) {
        return save(context, locked, "APPROVAL_STALE", "UPDATE approval_requests SET status = 'STALE' WHERE id = ?",
                locked.approval().id().value());
    }

    private Approval save(OperationContext context, Locked before, String auditAction, String sql, Object... params) {
        jdbc.sql(sql).params(params).update();
        Approval after = get(before.approval().id());
        context.audit(new AuditEntry(auditAction, "Approval", after.id().value(), before.approval(), after, context.today()));
        return after;
    }

    private boolean fresh(Locked locked) {
        return currentState(action(locked.approval().type()), locked.approval().proposal()).equals(locked.observedState());
    }

    private ApprovedAction<?> action(ApprovalType type) {
        ApprovedAction<?> action = actions.get(type);
        if (action == null) {
            throw new IllegalStateException("승인 거래의 구현이 없다: " + type);
        }
        return action;
    }

    private <P> String validatedState(ApprovedAction<P> action, OperationContext context, JsonNode content) {
        P proposal = json.treeToValue(content, action.proposalType());
        action.validate(context, proposal);
        return action.observedState(proposal);
    }

    private <P> String currentState(ApprovedAction<P> action, JsonNode content) {
        return action.observedState(json.treeToValue(content, action.proposalType()));
    }

    private <P> void run(ApprovedAction<P> action, OperationContext context, JsonNode content) {
        action.execute(context, json.treeToValue(content, action.proposalType()));
    }

    private static void requireNotRequester(Approval approval, Actor actor) {
        if (approval.requestedBy().equals(actor.id())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "자기가 요청한 것은 결정할 수 없다");
        }
    }

    private static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, "승인 요청을 찾을 수 없다");
    }

    private <T> List<T> find(String condition, Function<Locked, T> mapper, Object... params) {
        return jdbc.sql("SELECT * FROM approval_requests " + condition).params(params)
                .query((row, number) -> mapper.apply(new Locked(map(row), row.getString("observed_state")))).list();
    }

    private Approval map(ResultSet row) throws SQLException {
        var operation = row.getObject("executed_operation_id", UUID.class);
        return new Approval(new ApprovalId(row.getObject("id", UUID.class)), ApprovalType.valueOf(row.getString("type")),
                new CustomerId(row.getObject("customer_id", UUID.class)), row.getObject("target_id", UUID.class),
                json.readTree(row.getString("proposal")), row.getString("reason"),
                ApprovalStatus.valueOf(row.getString("status")), row.getString("requested_by"),
                SqlTime.get(row, "requested_at"), row.getString("decided_by"), SqlTime.get(row, "decided_at"),
                row.getString("decision_reason"), operation == null ? null : new OperationId(operation));
    }
}
