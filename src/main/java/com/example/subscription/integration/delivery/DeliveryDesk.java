package com.example.subscription.integration.delivery;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.EventId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import org.springframework.stereotype.Service;

/** 전달되지 않은 건을 담당자가 확인하고 처리한다(R06-05, Q26). */
@Service
public class DeliveryDesk {

    private static final int PAGE_SIZE = 100;

    private final Operations operations;
    private final DeliveryStore store;

    DeliveryDesk(Operations operations, DeliveryStore store) {
        this.operations = operations;
        this.store = store;
    }

    /** 담당자가 고르는 처리. */
    enum Decision {
        SEND_AGAIN("DELIVERY_SENT_AGAIN"),
        CLOSE("DELIVERY_CLOSED");

        private final String auditAction;

        Decision(String auditAction) {
            this.auditAction = auditAction;
        }
    }

    /** 오래된 것부터 돌려준다. */
    public List<Delivery> findByStatus(DeliveryStatus status, Actor actor) {
        requireReader(actor);
        return store.findByStatus(status, PAGE_SIZE);
    }

    /** 채권 같은 대상 하나의 전달 결과. 최근 것부터 돌려준다. */
    public List<Delivery> findByAggregate(UUID aggregateId, Actor actor) {
        requireReader(actor);
        return store.findByAggregate(aggregateId, PAGE_SIZE);
    }

    /** 같은 이벤트 번호로 다시 보내게 한다. 실패 횟수는 0부터 다시 센다. */
    public Delivery sendAgain(EventId id, Destination destination, String reason, String requestKey, Actor actor) {
        return handle(id, destination, Decision.SEND_AGAIN, reason, requestKey, actor);
    }

    /** 보내지 않고 끝낸다. 다른 방법으로 알렸을 때처럼 사유를 남긴다. */
    public Delivery close(EventId id, Destination destination, String reason, String requestKey, Actor actor) {
        return handle(id, destination, Decision.CLOSE, reason, requestKey, actor);
    }

    @TlaAction("R06.Operator")
    private Delivery handle(EventId id, Destination destination, Decision decision, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR);
        if (reason == null || reason.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "사유를 적어야 한다");
        }
        record Request(EventId eventId, Destination destination, Decision decision) {
        }
        var customer = store.find(id, destination).orElseThrow(DeliveryDesk::notFound).customerId();
        var command = new OperationCommand(OperationType.HANDLE_DELIVERY, requestKey, new Request(id, destination, decision),
                actor, customer, null, reason);
        return operations.execute(command, Delivery.class, context -> apply(context, id, destination, decision));
    }

    private Delivery apply(OperationContext context, EventId id, Destination destination, Decision decision) {
        Delivery before = store.lock(id, destination).orElseThrow(DeliveryDesk::notFound);
        if (before.status() != DeliveryStatus.DEAD) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "담당자 목록에 오른 건만 처리할 수 있다: " + before.status());
        }
        switch (decision) {
            case SEND_AGAIN -> store.sendAgain(id, destination, context.recordedAt());
            case CLOSE -> store.close(id, destination, context.actor().id(), context.reason(), context.recordedAt());
        }
        Delivery after = store.find(id, destination).orElseThrow();
        context.audit(new AuditEntry(decision.auditAction, "Delivery", id.value(), before, after, context.today()));
        return after;
    }

    private static void requireReader(Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR, Role.SUPPORT_READONLY);
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, "전달 기록을 찾을 수 없다");
    }
}
