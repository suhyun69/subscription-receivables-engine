package com.example.subscription.payment.application;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.UUID;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Service;

/** 납부기한이 지난 미수를 채권과 납부기한마다 한 번 알린다(R04-05). 결제 실패와는 상관없다. */
@Service
public class OverdueNotices {

    private final Operations operations;
    private final PaymentStore store;
    private final ReceivableQueries receivables;
    private final BusinessTime time;

    OverdueNotices(Operations operations, PaymentStore store, ReceivableQueries receivables, BusinessTime time) {
        this.operations = operations;
        this.store = store;
        this.receivables = receivables;
        this.time = time;
    }

    public void notifyOverdue() {
        LocalDate today = time.today();
        PaymentProcessor.each(store::customersWithCases, CustomerId::value, customer ->
                receivables.outstandingOf(customer).stream().filter(receivable -> receivable.overdueOn(today))
                        .forEach(this::notifyOnce));
    }

    private void notifyOnce(Receivable seen) {
        record Request(UUID receivableId, LocalDate dueDate) {
        }
        // 요청 번호, 내용, 발생일이 날마다 같아야 다음 날 다시 실행해도 처음 결과를 받고 끝난다.
        var command = new OperationCommand(OperationType.MARK_OVERDUE, "overdue:" + seen.id() + ":" + seen.dueDate(),
                new Request(seen.id().value(), seen.dueDate()), PaymentTransactions.SYSTEM, seen.customerId(),
                seen.dueDate().plusDays(1), null);
        try {
            operations.execute(command, Void.class, context -> {
                Receivable receivable = receivables.get(seen.id());
                if (!receivable.dueDate().equals(seen.dueDate()) || !receivable.overdueOn(context.today())) {
                    throw new NothingToDo("그 사이 납부했거나 기한이 바뀌었다");
                }
                context.audit(new AuditEntry("RECEIVABLE_OVERDUE", "Receivable", receivable.id().value(), null, receivable,
                        context.occurredOn()));
                var payload = new LinkedHashMap<String, Object>();
                payload.put("customerId", receivable.customerId().toString());
                payload.put("dueDate", receivable.dueDate().toString());
                payload.put("amountMinor", receivable.balance().amount());
                payload.put("balanceMinor", receivable.balance().amount());
                payload.put("currency", "KRW");
                context.publish(new DomainEvent(EventType.RECEIVABLE_OVERDUE, receivable.id().value(), payload));
                return null;
            });
        } catch (NothingToDo e) {
            // 다른 채권은 계속 확인한다.
        }
    }
}
