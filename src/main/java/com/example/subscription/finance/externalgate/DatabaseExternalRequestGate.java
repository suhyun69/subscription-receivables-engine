package com.example.subscription.finance.externalgate;

import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.SqlTime;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * 스위치는 DB에, 복구 번호는 DB 밖의 설정에 둔다. DB를 백업으로 되돌리면 스위치도 켜진 상태로 돌아가지만,
 * 올려 둔 복구 번호와 DB의 번호가 달라 막힌다.
 */
@Component
class DatabaseExternalRequestGate implements ExternalRequestGate {

    private static final UUID ENTITY = new UUID(0, 1);

    private final JdbcClient jdbc;
    private final long currentEpoch;

    DatabaseExternalRequestGate(JdbcClient jdbc, RecoveryProperties properties) {
        this.jdbc = jdbc;
        this.currentEpoch = properties.recoveryEpoch();
    }

    private record State(boolean enabled, long recoveryEpoch, long reconciledEpoch) {
    }

    @Override
    @TlaVariable("R08.auto")
    public boolean isOpen() {
        return open(read(""));
    }

    @Override
    public void requireOpen(OperationContext context) {
        if (!open(read("FOR SHARE"))) {
            throw new BusinessException(ErrorCode.EXTERNAL_REQUESTS_STOPPED, "결제와 환불 요청이 멈춰 있다");
        }
    }

    @Override
    public void markReconciled(OperationContext context) {
        State before = read("FOR UPDATE");
        change(context, "RECONCILED", new State(before.enabled(), before.recoveryEpoch(), currentEpoch));
    }

    @Override
    public void turnOn(OperationContext context) {
        if (context.actor().has(Role.SYSTEM)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "결제와 환불 요청은 사람이 다시 켜야 한다");
        }
        if (read("FOR UPDATE").reconciledEpoch() != currentEpoch) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "결제사와 은행 자료의 대조를 먼저 끝내야 한다");
        }
        change(context, "TURNED_ON", new State(true, currentEpoch, currentEpoch));
    }

    @Override
    public void turnOff(OperationContext context) {
        State before = read("FOR UPDATE");
        change(context, "TURNED_OFF", new State(false, before.recoveryEpoch(), before.reconciledEpoch()));
    }

    private boolean open(State state) {
        return state.enabled() && state.recoveryEpoch() == currentEpoch;
    }

    private State read(String lock) {
        return jdbc.sql("SELECT enabled, recovery_epoch, reconciled_epoch FROM external_request_gate WHERE id = 1 " + lock)
                .query(State.class).single();
    }

    private void change(OperationContext context, String action, State after) {
        State before = read("FOR UPDATE");
        jdbc.sql("""
                UPDATE external_request_gate SET enabled = ?, recovery_epoch = ?, reconciled_epoch = ?,
                    changed_by = ?, changed_at = ? WHERE id = 1""")
                .params(after.enabled(), after.recoveryEpoch(), after.reconciledEpoch(), context.actor().id(),
                        SqlTime.toSql(context.recordedAt())).update();
        context.audit(new AuditEntry(action, "ExternalRequestGate", ENTITY, before, after, context.today()));
    }
}
