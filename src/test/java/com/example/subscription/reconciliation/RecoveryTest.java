package com.example.subscription.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLException;
import java.util.UUID;

import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CaseId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaInvariant;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.reconciliation.application.ExternalRequestSwitch;
import com.example.subscription.reconciliation.application.ExternalTransaction.Type;
import com.example.subscription.testing.IntegrationTest;
import com.example.subscription.testing.TestPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** 백업에서 복원한 뒤의 대조와 재개. 결제와 환불이 보내기 전에 부르는 {@code requireOpen}으로 확인한다. */
@IntegrationTest
class RecoveryTest extends ReconciliationFixture {

    private static final String FINANCE = "FINANCE_OPERATOR";
    private static final String REASON = "{\"reason\": \"복원 뒤 대조\"}";

    @Autowired
    ExternalRequestSwitch requests;
    @Autowired
    ExternalRequestGate gate;

    /** 백업 뒤에 받은 결제가 사라졌고, 백업에는 스위치가 켜져 있다(R08_bad_autoresume). */
    @Test
    @TlaInvariant("R08.R08_06_NoSendBeforeCheck")
    void R08_06_복원하면_대조를_끝내고_사람이_켤_때까지_결제와_환불_요청이_막힌다() throws Exception {
        cardPaid("pg-1", 10_000, scenario.opened(customer, 10_000));
        requireOpen();

        restoreBackup();
        ReceivableId receivable = scenario.opened(customer, 10_000);
        assertThat(jdbc.sql("SELECT enabled FROM external_request_gate").query(Boolean.class).single()).isTrue();
        assertStopped();
        assertThatThrownBy(() -> requests.turnOn("재개", key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));

        // 결제사에는 있는데 DB에는 없는 결제를 처리하기 전에는 대조를 끝낼 수 없다.
        CaseId missing = register(Type.CARD_PAYMENT, "pg-1", 10_000).cases().getFirst().id();
        assertThatThrownBy(() -> requests.finishRecoveryCheck("대조 끝", key(), KIM)).satisfies(is(ErrorCode.INVALID_STATE));
        assertStopped();
        cardPaid("pg-1", 10_000, receivable);
        cases.assign(missing, "kim", null, key(), KIM);
        cases.investigate(missing, null, "백업 뒤의 결제", "다시 수납", null, key(), KIM);
        cases.close(missing, null, null, null, key(), KIM);

        assertThat(requests.finishRecoveryCheck("대조 끝", key(), KIM).open()).isFalse();
        assertStopped();
        assertThatThrownBy(() -> requests.turnOn("재개", key(), Actor.system("recovery"))).satisfies(is(ErrorCode.FORBIDDEN));
        assertStopped();
        assertThat(requests.turnOn("재개", key(), KIM).open()).isTrue();
        requireOpen();
        assertThat(balance(receivable)).isZero();
    }

    @Test
    void API로_상태를_보고_대조를_끝내고_켜고_끈다() throws Exception {
        restoreBackup();
        register(Type.REFUND, "r-1", 1_000);
        mvc.perform(get("/admin/external-requests").with(as("kim", FINANCE))).andExpect(status().isOk())
                .andExpect(jsonPath("$.open").value(false)).andExpect(jsonPath("$.unresolvedMissing").value(0))
                .andExpect(jsonPath("$.uncomparedTransactions").value(1));
        send("/admin/external-requests/turn-on", FINANCE, "k1", REASON).andExpect(status().isConflict());
        send("/admin/external-requests/finish-recovery-check", FINANCE, "k2", "{}").andExpect(status().isBadRequest());
        send("/admin/external-requests/finish-recovery-check", "COLLECTION_OPERATOR", "k3", REASON).andExpect(status().isForbidden());
        send("/admin/external-requests/finish-recovery-check", FINANCE, "k4", REASON).andExpect(status().isOk())
                .andExpect(jsonPath("$.open").value(false));
        send("/admin/external-requests/turn-on", "APPROVER", "k5", REASON).andExpect(status().isForbidden());
        send("/admin/external-requests/turn-on", FINANCE, "k6", REASON).andExpect(jsonPath("$.open").value(true));
        send("/admin/external-requests/turn-off", FINANCE, "k7", REASON).andExpect(jsonPath("$.open").value(false));
        assertStopped();
        // 복원한 것이 아니면 다시 대조하지 않고 켤 수 있다.
        send("/admin/external-requests/turn-on", FINANCE, "k8", REASON).andExpect(jsonPath("$.open").value(true));
        mvc.perform(get("/admin/external-requests").with(as("kim", "SUPPORT_READONLY"))).andExpect(status().isForbidden());
    }

    /** 백업 뒤의 자료를 지우고 스위치를 켜진 상태로 되돌린다. 테스트 설정의 복구 번호는 0이고 백업의 번호는 그보다 앞선 -1이다. */
    private static void restoreBackup() throws SQLException {
        TestPostgres.reset();
        try (var owner = TestPostgres.connectAsOwner(); var statement = owner.createStatement()) {
            statement.execute("UPDATE external_request_gate SET enabled = true, recovery_epoch = -1, reconciled_epoch = -1");
        }
    }

    private void requireOpen() {
        inOperation(OperationType.DISPATCH_PAYMENT, Actor.system("payment"), Boolean.class, context -> {
            gate.requireOpen(context);
            context.audit(new AuditEntry("TEST", "Test", new UUID(0, 0),
                    null, null, context.today()));
            return true;
        });
    }

    private void assertStopped() {
        assertThat(gate.isOpen()).isFalse();
        for (var type : new OperationType[] {OperationType.DISPATCH_PAYMENT, OperationType.DISPATCH_REFUND}) {
            assertThatThrownBy(() -> inOperation(type, Actor.system("worker"), Boolean.class, context -> {
                gate.requireOpen(context);
                return true;
            })).satisfies(is(ErrorCode.EXTERNAL_REQUESTS_STOPPED));
        }
    }
}
