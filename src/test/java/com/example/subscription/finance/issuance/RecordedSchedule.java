package com.example.subscription.finance.issuance;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.testing.Resettable;
import org.springframework.context.annotation.Primary;

/** 회수 일정을 어떻게 불렀는지 기억한다. 결제 모듈이 들어와도 이 테스트에서는 이것을 쓴다. */
@Primary
class RecordedSchedule implements CollectionSchedule, Resettable {

    record Call(String method, ReceivableId receivable, LocalDate date) {
    }

    private final List<Call> calls = new CopyOnWriteArrayList<>();

    List<Call> calls() {
        return List.copyOf(calls);
    }

    @Override
    public void open(OperationContext context, ReceivableId receivableId, CustomerId customerId,
            PolicyVersionId dunningPolicyId, LocalDate collectionDate) {
        context.requireCustomer(customerId);
        calls.add(new Call("open", receivableId, collectionDate));
    }

    @Override
    public void reopen(OperationContext context, ReceivableId receivableId, CustomerId customerId,
            PolicyVersionId dunningPolicyId, LocalDate collectionDate) {
        context.requireCustomer(customerId);
        calls.add(new Call("reopen", receivableId, collectionDate));
    }

    @Override
    public void moveTo(OperationContext context, ReceivableId receivableId, LocalDate collectionDate) {
        calls.add(new Call("moveTo", receivableId, collectionDate));
    }

    @Override
    public void stop(OperationContext context, ReceivableId receivableId, String reason) {
        calls.add(new Call("stop", receivableId, null));
    }

    @Override
    public void reset() {
        calls.clear();
    }
}
