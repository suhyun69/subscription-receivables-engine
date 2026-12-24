package com.example.subscription.payment.application;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionHistory;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import org.springframework.stereotype.Component;

/** 회수를 바꾸는 여러 거래가 함께 쓰는 판단. 고객 락을 잡은 거래 안에서 부른다. */
@Component
class CollectionRules {

    private final PaymentStore store;
    private final ReceivableQueries receivables;
    private final CatalogQueries catalog;
    private final SubscriptionCommands subscriptions;

    CollectionRules(PaymentStore store, ReceivableQueries receivables, CatalogQueries catalog,
            SubscriptionCommands subscriptions) {
        this.store = store;
        this.receivables = receivables;
        this.catalog = catalog;
        this.subscriptions = subscriptions;
    }

    /** 받을 돈이 없거나, 다 받은 뒤 충당 취소나 상각 취소로만 되살아난 채권이다. 자동으로 결제하지 않는다(Q09, Q39). */
    boolean finished(Receivable receivable) {
        return !receivable.balance().positive() || CollectionHistory.finished(receivables.movements(receivable.id()));
    }

    /** 이 거래가 청구를 더하기 전에 이미 끝난 채권이었는가. */
    boolean finishedBefore(OperationContext context, ReceivableId id) {
        return CollectionHistory.finished(receivables.movements(id).stream()
                .filter(movement -> !movement.operationId().equals(context.id())).toList());
    }

    List<Integer> retryAfterDays(CollectionCase collection) {
        return catalog.dunningPolicy(collection.dunningPolicyId()).retryAfterDays();
    }

    /** 마지막으로 자동결제를 보낸 날(서울). 없으면 {@code null}. 고객이 직접 낸 날은 예정일을 바꾸지 않는다(Q47). */
    LocalDate lastSentOn(ReceivableId id) {
        return store.attemptsOf(id).stream().filter(attempt -> !attempt.direct()).map(PaymentAttempt::dispatchedAt).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).map(BusinessTime::dateOf).orElse(null);
    }

    /**
     * 수단이 바뀌지 않은 채 마지막 재시도일이 지났고 미수가 남았으면 이용을 정지한다(Q46). 횟수가 남았어도 그렇다.
     * 충당 취소로 되살아난 미수로는 정지하지 않고(Q39), 고객이 직접 낸 결제의 결과를 모르면 나올 때까지 미룬다.
     *
     * @return 판단을 마친 회수. 아직 때가 아니면 {@code collection} 그대로다
     */
    CollectionCase suspendIfMethodWaitOver(OperationContext context, CollectionCase collection) {
        List<Integer> retryAfterDays = retryAfterDays(collection);
        Receivable receivable = receivables.get(collection.receivableId());
        if (!collection.methodWaitOver(retryAfterDays, context.today()) || finished(receivable)
                || store.unresolvedAttempt(collection.receivableId()).isPresent()) {
            return collection;
        }
        CollectionCase ended = collection.methodWaitEnded(retryAfterDays);
        store.save(context, "PAYMENT_METHOD_WAIT_ENDED", collection, ended);
        subscriptions.suspendForArrears(context, receivable.subscriptionId());
        return ended;
    }

    /** 결제일이 지나도 더 보낼 것이 없게 닫는다. 준비만 한 결제는 보내지 않는다(R04-07). */
    void close(OperationContext context, CollectionCase collection) {
        cancelPrepared(context, collection.receivableId());
        store.save(context, "COLLECTION_CLOSED", collection, collection.closed());
    }

    void cancelPrepared(OperationContext context, ReceivableId id) {
        store.unresolvedAttempt(id).filter(attempt -> attempt.status() == AttemptStatus.PREPARED)
                .ifPresent(attempt -> store.save(context, "PAYMENT_NOT_SENT", attempt, attempt.cancelled(context.recordedAt())));
    }
}
