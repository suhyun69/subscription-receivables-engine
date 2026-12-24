package com.example.subscription.reconciliation.application;

import java.util.Map;
import java.util.function.Consumer;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 결제와 환불 요청의 중지와 재개(R08-06, Q27). 백업에서 복원하면 막힌 채 시작하고, 사람이 결제사·은행 자료와
 * 대조를 끝냈다고 기록한 뒤에 따로 켜야 풀린다.
 */
@Service
public class ExternalRequestSwitch {

    private final Operations operations;
    private final ExternalRequestGate gate;
    private final ReconciliationCaseService cases;
    private final JdbcClient jdbc;

    ExternalRequestSwitch(Operations operations, ExternalRequestGate gate, ReconciliationCaseService cases, JdbcClient jdbc) {
        this.operations = operations;
        this.gate = gate;
        this.cases = cases;
        this.jdbc = jdbc;
    }

    /**
     * @param open                   결제와 환불 요청이 나가는가
     * @param unresolvedMissing      끝나지 않은 누락 차이의 수. 0이어야 대조를 끝낼 수 있다
     * @param uncomparedTransactions 등록했지만 비교하지 못한 외부 거래의 수. 사람이 직접 확인한다
     */
    public record State(boolean open, long unresolvedMissing, long uncomparedTransactions) {
    }

    /**
     * 대조가 끝났음을 기록한다. 외부에만 있는 거래를 처리하지 않고 켜면 이미 받은 돈을 다시 결제할 수 있으므로,
     * 누락 차이가 남아 있으면 거부한다. 이것만으로는 켜지지 않는다.
     */
    @TlaAction("R08.Reconcile")
    public State finishRecoveryCheck(String reason, String requestKey, Actor actor) {
        return change(OperationType.FINISH_RECOVERY_CHECK, "reconciled", reason, requestKey, actor, context -> {
            if (cases.countUnresolvedMissing() > 0) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "누락된 거래의 차이 건을 먼저 종료해야 한다");
            }
            gate.markReconciled(context);
        });
    }

    @TlaAction("R08.TurnOn")
    public State turnOn(String reason, String requestKey, Actor actor) {
        return change(OperationType.SWITCH_EXTERNAL_REQUESTS, "on", reason, requestKey, actor, gate::turnOn);
    }

    public State turnOff(String reason, String requestKey, Actor actor) {
        return change(OperationType.SWITCH_EXTERNAL_REQUESTS, "off", reason, requestKey, actor, gate::turnOff);
    }

    public State state(Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        return state();
    }

    private State change(OperationType type, String action, String reason, String requestKey, Actor actor,
            Consumer<OperationContext> change) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
        var command = new OperationCommand(type, requestKey, Map.of("action", action), actor, null, null, reason);
        return operations.execute(command, State.class, context -> {
            change.accept(context);
            return state();
        });
    }

    private State state() {
        long uncompared = jdbc.sql("SELECT count(*) FROM external_transactions WHERE result IS NULL").query(Long.class).single();
        return new State(gate.isOpen(), cases.countUnresolvedMissing(), uncompared);
    }
}
