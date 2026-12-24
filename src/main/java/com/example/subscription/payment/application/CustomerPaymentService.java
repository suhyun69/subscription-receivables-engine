package com.example.subscription.payment.application;

import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.payment.domain.PaymentMethod;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Service;

/** 고객이 등록한 결제수단으로 미수를 직접 낸다. 결제사에 보내는 새 출금 요청이라 횟수에 든다(R04-02). */
@Service
public class CustomerPaymentService {

    /** 고객에게 보이는 결제 상태. */
    public enum Outcome { SUCCEEDED, FAILED, CONFIRMING }

    public record PaymentView(AttemptId attemptId, ReceivableId receivableId, Money amount, Outcome outcome) {
    }

    /** @param sender 이 거래를 저장한 호출. 같은 요청 번호로 다시 온 호출은 저장된 값을 받으므로 자기 것과 다르다 */
    private record Started(AttemptId attempt, UUID sender) {
    }

    private final Operations operations;
    private final PaymentStore store;
    private final CollectionRules rules;
    private final PaymentTransactions transactions;
    private final PaymentProcessor processor;
    private final ReceivableQueries receivables;

    CustomerPaymentService(Operations operations, PaymentStore store, CollectionRules rules, PaymentTransactions transactions,
            PaymentProcessor processor, ReceivableQueries receivables) {
        this.operations = operations;
        this.store = store;
        this.rules = rules;
        this.transactions = transactions;
        this.processor = processor;
        this.receivables = receivables;
    }

    /** 남은 금액 전부를 결제한다. 응답이 없으면 {@link Outcome#CONFIRMING}이고 결과는 나중에 확인한다. */
    public PaymentView pay(ReceivableId id, String requestKey, Actor actor) {
        CustomerId customer = ownerOf(id, actor);
        UUID me = UUID.randomUUID();
        record Request(UUID receivableId) {
        }
        var command = new OperationCommand(OperationType.DISPATCH_PAYMENT, requestKey, new Request(id.value()), actor, customer,
                null, null);
        var started = operations.execute(command, Started.class, context -> new Started(start(context, id), me));
        if (started.sender().equals(me)) {
            processor.request(started.attempt());
        }
        return view(store.attempt(started.attempt()));
    }

    /** 고객이 기다리고 있으므로 준비와 전송 저장을 한 거래로 한다. 막히면 준비한 결제도 남지 않는다. */
    private AttemptId start(OperationContext context, ReceivableId id) {
        CollectionCase collection = store.collectionCase(id);
        if (store.unresolvedAttempt(id).isPresent()) {
            throw new BusinessException(ErrorCode.RESULT_PENDING, "결과를 확인하고 있는 결제가 있다");
        }
        Receivable receivable = receivables.get(id);
        if (!receivable.balance().positive()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "낼 금액이 없다");
        }
        if (collection.status() == CollectionStatus.STOPPED) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "결제가 중단된 청구다. 담당자에게 문의해야 한다");
        }
        if (collection.remainingAttempts() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "결제할 수 있는 횟수를 모두 썼다. 계좌로 입금해야 한다");
        }
        PaymentMethod method = transactions.usableMethod(collection);
        if (collection.status() == CollectionStatus.NEEDS_METHOD || method == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "결제수단을 먼저 바꿔야 한다");
        }
        if (collection.waiting() && rules.finished(receivable)) {
            // 충당 취소로 되살아난 미수다. 고객은 낼 수 있지만 실패해도 자동으로 다시 결제하지 않는다(Q39).
            rules.close(context, collection);
            collection = store.collectionCase(id);
        }
        PaymentAttempt attempt = transactions.create(context, receivable, method);
        transactions.startSending(context, collection, attempt);
        return attempt.id();
    }

    /** 결제를 보낸 고객이 나중에 결과를 확인한다. */
    public PaymentView find(AttemptId id, Actor actor) {
        PaymentAttempt attempt = store.attempt(id);
        actor.requireAccessTo(attempt.customerId());
        return view(attempt);
    }

    private CustomerId ownerOf(ReceivableId id, Actor actor) {
        actor.requireAny(Role.CUSTOMER);
        CustomerId customer = receivables.get(id).customerId();
        // 담당자 역할을 함께 가진 사람도 다른 고객의 카드로 결제할 수 없다.
        if (!customer.equals(actor.customerId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "찾을 수 없다");
        }
        return customer;
    }

    private static PaymentView view(PaymentAttempt attempt) {
        Outcome outcome = switch (attempt.status()) {
            case SUCCEEDED -> Outcome.SUCCEEDED;
            case FAILED, CANCELLED_UNSENT -> Outcome.FAILED;
            case PREPARED, DISPATCHING, UNKNOWN -> Outcome.CONFIRMING;
        };
        return new PaymentView(attempt.id(), attempt.receivableId(), attempt.amount(), outcome);
    }
}
