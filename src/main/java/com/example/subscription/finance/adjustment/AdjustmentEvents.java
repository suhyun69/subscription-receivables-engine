package com.example.subscription.finance.adjustment;

import java.util.Map;

import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.Receivable;

/** 조정과 상각을 외부에 알린다. 완납과 재개는 채권 원장이, 청구 문서는 billing이 알린다. */
final class AdjustmentEvents {

    private AdjustmentEvents() {
    }

    /** @param adjustment 조정의 종류. 예: {@code CREDIT} */
    static void publish(OperationContext context, EventType type, String adjustment, Receivable before, Receivable after) {
        context.publish(new DomainEvent(type, after.id().value(), Map.of(
                "customerId", after.customerId().toString(),
                "cycleId", after.cycleId().toString(),
                "adjustment", adjustment,
                "principalChangeMinor", after.principal().minus(before.principal()).amount(),
                "allocatedChangeMinor", after.allocated().minus(before.allocated()).amount(),
                "writtenOffChangeMinor", after.writtenOff().minus(before.writtenOff()).amount(),
                "balanceMinor", after.balance().amount(),
                "currency", "KRW")));
    }
}
