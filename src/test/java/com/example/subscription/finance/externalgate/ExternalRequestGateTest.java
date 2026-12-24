package com.example.subscription.finance.externalgate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.testing.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class ExternalRequestGateTest {

    private static final Actor KIM = new Actor("kim", Set.of(Role.FINANCE_OPERATOR), null);

    @Autowired
    Operations operations;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    ExternalRequestGate gate;

    @Test
    void 끄면_막히고_켜면_풀린다() {
        assertThat(gate.isOpen()).isTrue();
        change(KIM, gate::turnOff);
        assertThat(gate.isOpen()).isFalse();
        assertThatThrownBy(() -> change(KIM, gate::requireOpen)).satisfies(is(ErrorCode.EXTERNAL_REQUESTS_STOPPED));
        change(KIM, gate::turnOn);
        assertThat(gate.isOpen()).isTrue();
    }

    @Test
    void 백업에서_복원하면_대조하고_사람이_켤_때까지_막힌다() {
        // DB는 백업 시점의 "켜짐"으로 돌아왔고, 설정의 복구 번호만 1로 올렸다.
        var restored = new DatabaseExternalRequestGate(jdbc, new RecoveryProperties(1L));
        assertThat(jdbc.sql("SELECT enabled FROM external_request_gate").query(Boolean.class).single()).isTrue();
        assertThat(restored.isOpen()).isFalse();

        assertThatThrownBy(() -> change(KIM, restored::turnOn)).satisfies(is(ErrorCode.INVALID_STATE));
        change(KIM, restored::markReconciled);
        assertThat(restored.isOpen()).isFalse();
        assertThatThrownBy(() -> change(Actor.system("recovery"), restored::turnOn)).satisfies(is(ErrorCode.FORBIDDEN));
        change(KIM, restored::turnOn);
        assertThat(restored.isOpen()).isTrue();

        // 다시 복원하면 다시 막힌다.
        assertThat(new DatabaseExternalRequestGate(jdbc, new RecoveryProperties(2L)).isOpen()).isFalse();
    }

    @Test
    void 복구_번호를_정하지_않으면_시작하지_않는다() {
        assertThatThrownBy(() -> new RecoveryProperties(null)).isInstanceOf(IllegalArgumentException.class);
    }

    private void change(Actor actor, Consumer<OperationContext> body) {
        operations.execute(new OperationCommand(OperationType.SWITCH_EXTERNAL_REQUESTS, UUID.randomUUID().toString(), "", actor,
                null, null, "사유"), Void.class, context -> {
                    body.accept(context);
                    return null;
                });
    }

    private static Consumer<Throwable> is(ErrorCode code) {
        return e -> assertThat(e).isInstanceOfSatisfying(BusinessException.class, b -> assertThat(b.code()).isEqualTo(code));
    }
}
