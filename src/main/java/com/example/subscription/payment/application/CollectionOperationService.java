package com.example.subscription.payment.application;

import java.time.Instant;
import java.util.List;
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
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.PaymentTransactions.Evidence;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Service;

/** 담당자의 회수 조회와 처리. */
@Service
public class CollectionOperationService {

    private static final int PAGE = 100;

    /** 회수, 남은 금액, 시도별 결과(R04-03). */
    public record CollectionView(CollectionCase collection, Money remaining, List<PaymentAttempt> attempts) {
    }

    /**
     * 결제사의 관리 화면이나 증빙으로 확인한 결과(Q02).
     *
     * @param charged    출금됐는가
     * @param txnId      출금됐으면 결제사의 거래 번호
     * @param occurredAt 출금됐으면 승인된 시각
     */
    public record ConfirmedResult(boolean charged, String txnId, Instant occurredAt, String proofRef) {
    }

    private final Operations operations;
    private final PaymentStore store;
    private final PaymentTransactions transactions;
    private final CollectionSchedule schedule;
    private final ReceivableQueries receivables;

    CollectionOperationService(Operations operations, PaymentStore store, PaymentTransactions transactions,
            CollectionSchedule schedule, ReceivableQueries receivables) {
        this.operations = operations;
        this.store = store;
        this.transactions = transactions;
        this.schedule = schedule;
        this.receivables = receivables;
    }

    /** 먼저 만든 회수부터 최대 100건. 다음 쪽은 마지막 회수의 채권 번호를 {@code after}로 넘긴다. */
    public List<CollectionView> search(CollectionStatus status, CustomerId customer, ReceivableId after, Actor actor) {
        requireReader(actor);
        return store.searchCases(status, customer, after, PAGE).stream().map(this::view).toList();
    }

    public CollectionView find(ReceivableId id, Actor actor) {
        requireReader(actor);
        return view(store.collectionCase(id));
    }

    /** 자동 회수를 중단한다(R04-07). 이미 보낸 결제의 결과는 계속 확인한다. */
    public CollectionView stop(ReceivableId id, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        requireText(reason, "사유를 적어야 한다");
        record Request(UUID receivableId) {
        }
        var command = new OperationCommand(OperationType.STOP_COLLECTION, requestKey, new Request(id.value()), actor,
                store.collectionCase(id).customerId(), null, reason);
        operations.execute(command, Void.class, context -> {
            if (store.collectionCase(id).status() == CollectionStatus.STOPPED) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이미 중단된 회수다");
            }
            schedule.stop(context, id, reason);
            return null;
        });
        return view(store.collectionCase(id));
    }

    /** 조회로 알 수 없는 결제의 결과를 담당자가 증빙으로 확정한다(Q02). */
    public CollectionView confirm(AttemptId id, ConfirmedResult confirmed, String reason, String requestKey, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR);
        requireText(reason, "사유를 적어야 한다");
        requireText(confirmed.proofRef(), "증빙을 적어야 한다");
        PaymentAttempt attempt = store.attempt(id);
        Result result;
        if (confirmed.charged()) {
            requireText(confirmed.txnId(), "결제사의 거래 번호를 적어야 한다");
            if (confirmed.occurredAt() == null) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "승인된 시각을 적어야 한다");
            }
            result = new Result.Succeeded(confirmed.txnId(), attempt.amount(), confirmed.occurredAt());
        } else {
            result = new Result.Declined(FailureClass.OTHER, reason);
        }
        transactions.learn(id, new Evidence(result, actor, requestKey, confirmed.proofRef(), reason));
        return view(store.collectionCase(attempt.receivableId()));
    }

    private CollectionView view(CollectionCase collection) {
        return new CollectionView(collection, receivables.get(collection.receivableId()).balance(),
                store.attemptsOf(collection.receivableId()));
    }

    private static void requireReader(Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR, Role.SUPPORT_READONLY);
    }

    private static void requireText(String text, String message) {
        if (text == null || text.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, message);
        }
    }
}
