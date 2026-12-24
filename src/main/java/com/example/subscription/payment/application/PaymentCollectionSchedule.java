package com.example.subscription.payment.application;

import java.time.LocalDate;

import com.example.subscription.catalog.application.port.CatalogQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 채권의 자동 회수 일정. 부르는 쪽의 거래에 참여한다. */
@Component
class PaymentCollectionSchedule implements CollectionSchedule {

    private static final Logger log = LoggerFactory.getLogger(PaymentCollectionSchedule.class);

    private final PaymentStore store;
    private final CollectionRules rules;
    private final CatalogQueries catalog;

    PaymentCollectionSchedule(PaymentStore store, CollectionRules rules, CatalogQueries catalog) {
        this.store = store;
        this.rules = rules;
        this.catalog = catalog;
    }

    @Override
    public void open(OperationContext context, ReceivableId receivableId, CustomerId customerId, PolicyVersionId dunningPolicyId,
            LocalDate collectionDate) {
        store.insert(context, CollectionCase.scheduled(receivableId, customerId, dunningPolicyId, collectionDate,
                catalog.dunningPolicy(dunningPolicyId).retryAfterDays().size()));
    }

    @Override
    public void reopen(OperationContext context, ReceivableId receivableId, CustomerId customerId,
            PolicyVersionId dunningPolicyId, LocalDate collectionDate) {
        CollectionCase before = store.findCase(receivableId).orElse(null);
        if (before == null) {
            open(context, receivableId, customerId, dunningPolicyId, collectionDate);
            return;
        }
        context.requireCustomer(before.customerId());
        if (before.status() != CollectionStatus.STOPPED && ended(context, before)) {
            store.save(context, "COLLECTION_RESTARTED", before, before.startingOn(collectionDate));
        }
    }

    /** 이 거래 전에 회수가 끝나 있었는가. 다 받은 회수는 닫는 신호가 없어 아직 결제일을 기다리는 상태일 수 있다. */
    private boolean ended(OperationContext context, CollectionCase collection) {
        return switch (collection.status()) {
            case CLOSED, EXHAUSTED -> true;
            case NEEDS_METHOD -> rules.finishedBefore(context, collection.receivableId())
                    || collection.upcomingSlot(rules.retryAfterDays(collection), rules.lastSentOn(collection.receivableId()),
                            context.today()).isEmpty();
            default -> rules.finishedBefore(context, collection.receivableId());
        };
    }

    /** 유료로 확정한 채권에는 언제나 일정이 있다. 없으면 {@link #stop}처럼 옮길 것이 없는 것으로 보되 흔적을 남긴다. */
    @Override
    public void moveTo(OperationContext context, ReceivableId receivableId, LocalDate collectionDate) {
        CollectionCase before = store.findCase(receivableId).orElse(null);
        if (before == null) {
            log.warn("자동 회수 일정이 없는 채권의 결제일을 옮기려 했다: {}", receivableId);
            return;
        }
        context.requireCustomer(before.customerId());
        boolean notStarted = before.status() == CollectionStatus.SCHEDULED || before.status() == CollectionStatus.NEEDS_METHOD;
        if (!notStarted || before.attemptsSent() > 0) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 결제를 보냈거나 끝난 회수의 결제일은 옮길 수 없다");
        }
        rules.cancelPrepared(context, receivableId);
        store.save(context, "COLLECTION_MOVED", before, before.movedTo(collectionDate));
    }

    @Override
    @TlaAction("R04.StopCollection")
    public void stop(OperationContext context, ReceivableId receivableId, String reason) {
        CollectionCase before = store.findCase(receivableId).orElse(null);
        if (before == null || before.status() == CollectionStatus.STOPPED) {
            return;
        }
        rules.cancelPrepared(context, receivableId);
        store.save(context, "COLLECTION_STOPPED", before, before.stopped(reason));
    }
}
