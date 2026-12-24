package com.example.subscription.payment.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.payment.application.LostPaymentService.LostKey;
import com.example.subscription.payment.application.port.FailureClass;
import com.example.subscription.payment.application.port.PaymentProvider;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.payment.domain.AttemptKind;
import com.example.subscription.payment.domain.AttemptStatus;
import com.example.subscription.payment.domain.CollectionCase;
import com.example.subscription.payment.domain.CollectionStatus;
import com.example.subscription.payment.domain.PaymentAttempt;
import com.example.subscription.payment.domain.PaymentMethod;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import com.example.subscription.subscription.application.port.SubscriptionCommands;
import org.springframework.stereotype.Component;

/**
 * 결제 시도를 바꾸는 거래. 메서드 하나가 거래 하나이고, 결제사는 부르지 않는다.
 *
 * <p>작업 프로세스의 거래는 요청 번호를 매번 새로 만든다. 번호를 고정하면 같은 결제를 집은 두 번째 프로세스가
 * 저장된 "보내라"는 결과를 받아 또 보낸다. 대신 고객 락을 잡고 상태를 다시 확인해, 먼저 온 쪽만 처리한다.
 */
@Component
class PaymentTransactions {

    static final Actor SYSTEM = Actor.system("payment");

    /** 결제 결과를 반영한 결과. */
    enum Learned {
        APPLIED,
        /** 같은 결과가 이미 반영돼 있다. */
        ALREADY,
        /** 이미 확정한 결과와 달라 사람이 확인해야 한다. */
        CONFLICT
    }

    /**
     * 결제 결과의 증거.
     *
     * @param proofRef 수납에 남길 증빙
     * @param reason   담당자가 확인했으면 그 사유
     */
    record Evidence(Result result, Actor actor, String requestKey, String proofRef, String reason) {
    }

    /** @param attempt 준비한 시도. 보낼 것이 없어 회수 상태만 바꿨으면 {@code null} */
    record Prepared(AttemptId attempt) {
    }

    /** @param send 보내기로 저장했는가. 아니면 필요 없어져 취소했다 */
    record Dispatched(boolean send) {
    }

    private record Target(UUID id) {
    }

    private final Operations operations;
    private final PaymentStore store;
    private final CollectionRules rules;
    private final ReceivableQueries receivables;
    private final Settlement settlement;
    private final SubscriptionCommands subscriptions;
    private final ReconciliationCases reconciliation;
    private final ExternalRequestGate gate;
    private final PaymentProvider provider;

    PaymentTransactions(Operations operations, PaymentStore store, CollectionRules rules, ReceivableQueries receivables,
            Settlement settlement, SubscriptionCommands subscriptions, ReconciliationCases reconciliation,
            ExternalRequestGate gate, PaymentProvider provider) {
        this.operations = operations;
        this.store = store;
        this.rules = rules;
        this.receivables = receivables;
        this.settlement = settlement;
        this.subscriptions = subscriptions;
        this.reconciliation = reconciliation;
        this.gate = gate;
        this.provider = provider;
    }

    /** 결제일이 된 회수의 결제를 준비한다. 받을 돈이 없으면 회수를 닫고, 결제수단이 없으면 등록될 때까지 멈춘다. */
    @TlaAction("R04.Prepare")
    Prepared prepare(ReceivableId id) {
        var command = new OperationCommand(OperationType.PREPARE_PAYMENT, UUID.randomUUID().toString(), new Target(id.value()),
                SYSTEM, store.collectionCase(id).customerId(), null, null);
        return operations.execute(command, Prepared.class, context -> {
            CollectionCase collection = store.collectionCase(id);
            if (!collection.waiting() || collection.nextAttemptOn().isAfter(context.today())
                    || store.unresolvedAttempt(id).isPresent()) {
                throw new NothingToDo("결제할 때가 아니다");
            }
            Receivable receivable = receivables.get(id);
            if (rules.finished(receivable)) {
                rules.close(context, collection);
                return new Prepared(null);
            }
            if (collection.remainingAttempts() <= 0) {
                store.save(context, "COLLECTION_EXHAUSTED", collection, collection.exhausted());
                return new Prepared(null);
            }
            PaymentMethod method = usableMethod(collection);
            if (method == null) {
                store.save(context, "PAYMENT_METHOD_NEEDED", collection, collection.needsMethod());
                return new Prepared(null);
            }
            return new Prepared(create(context, receivable, method, AttemptKind.AUTOMATIC).id());
        });
    }

    /** 새 시도를 저장한다. 그 채권의 남은 금액 전부다(Q21). */
    PaymentAttempt create(OperationContext context, Receivable receivable, PaymentMethod method, AttemptKind kind) {
        int number = store.nextAttemptNo(receivable.id());
        // 채권과 순번으로 정한다. 백업에서 복원해 같은 시도를 다시 만들어도 결제사가 두 번 출금하지 않는다.
        var attempt = new PaymentAttempt(AttemptId.newId(), receivable.id(), receivable.customerId(), number, kind,
                receivable.balance(), method.provider(), method.id(), requestKey(receivable.id(), number),
                AttemptStatus.PREPARED, null, null, null, context.recordedAt(), null, null);
        store.insert(context, "PAYMENT_PREPARED", attempt);
        return attempt;
    }

    static String requestKey(ReceivableId id, int attemptNo) {
        return id + "-" + attemptNo;
    }

    PaymentMethod usableMethod(CollectionCase collection) {
        return store.activeMethod(collection.customerId()).filter(method -> method.provider().equals(provider.code())).orElse(null);
    }

    /**
     * 준비한 결제를 보내기로 저장한다. 준비한 뒤 완납, 중단, 금액이나 수단의 변경이 있었으면 보내지 않고 취소한다(R04-07).
     * 이 거래가 저장된 뒤에만 결제사를 부른다. 그 사이에 죽으면 보냈는지 알 수 없으므로 미확인으로 다룬다.
     */
    @TlaAction("R04.Dispatch")
    boolean dispatch(AttemptId id) {
        var command = new OperationCommand(OperationType.DISPATCH_PAYMENT, UUID.randomUUID().toString(), new Target(id.value()),
                SYSTEM, store.attempt(id).customerId(), null, null);
        return operations.execute(command, Dispatched.class, context -> {
            PaymentAttempt attempt = store.attempt(id);
            if (attempt.status() != AttemptStatus.PREPARED) {
                throw new NothingToDo("이미 처리한 결제다");
            }
            CollectionCase collection = store.collectionCase(attempt.receivableId());
            Receivable receivable = receivables.get(attempt.receivableId());
            if (collection.waiting() && rules.finished(receivable)) {
                rules.close(context, collection);
                return new Dispatched(false);
            }
            PaymentMethod method = usableMethod(collection);
            boolean same = receivable.balance().equals(attempt.amount()) && method != null
                    && method.id().equals(attempt.paymentMethodId());
            if (!collection.waiting() || collection.remainingAttempts() <= 0 || !same) {
                // 금액이나 수단만 바뀌었으면 결제일이 그대로라 다음 실행에서 새로 준비한다.
                store.save(context, "PAYMENT_NOT_SENT", attempt, attempt.cancelled(context.recordedAt()));
                return new Dispatched(false);
            }
            startSending(context, attempt);
            store.save(context, "COLLECTION_ATTEMPTED", collection, collection.sent());
            return new Dispatched(true);
        }).send();
    }

    /** 받을 돈과 회수 상태를 확인한 거래에서 부른다. 자동결제면 부르는 쪽이 횟수를 센다(Q06, Q47). */
    @TlaAction({"R03.NewAttempt", "R08.Charge"})
    void startSending(OperationContext context, PaymentAttempt attempt) {
        gate.requireOpen(context);
        store.save(context, "PAYMENT_DISPATCHED", attempt, attempt.dispatching(context.recordedAt()));
    }

    /** 응답을 받지 못했다. 실패로 보지 않고 확인될 때까지 새 결제를 막는다(R03-04, R04-01). */
    @TlaAction({"R03.Timeout", "R04.Timeout"})
    void markUnknown(AttemptId id) {
        var command = new OperationCommand(OperationType.RESOLVE_PAYMENT, UUID.randomUUID().toString(), new Target(id.value()),
                SYSTEM, store.attempt(id).customerId(), null, null);
        operations.execute(command, Void.class, context -> {
            PaymentAttempt attempt = store.attempt(id);
            if (attempt.status() != AttemptStatus.DISPATCHING) {
                throw new NothingToDo("이미 처리한 결제다");
            }
            store.save(context, "PAYMENT_UNKNOWN", attempt, attempt.unknown());
            CollectionCase collection = store.collectionCase(attempt.receivableId());
            if (collection.status() == CollectionStatus.IN_FLIGHT) {
                store.save(context, "COLLECTION_VERIFYING", collection, collection.verifying());
            }
            context.publish(event(EventType.PAYMENT_UNKNOWN, attempt, attempt.amount(), Map.of()));
            return null;
        });
    }

    /**
     * 결제사가 받은 적이 없다고 확인한 요청을 같은 번호로 다시 보내기로 저장한다. 같은 출금 요청이라 횟수를 세지 않는다(Q06).
     *
     * @param seenDispatchedAt 조회하기 전에 본 전송 시각. 다른 프로세스가 먼저 다시 보냈으면 달라져 있다
     */
    void prepareResend(AttemptId id, Instant seenDispatchedAt) {
        var command = new OperationCommand(OperationType.DISPATCH_PAYMENT, UUID.randomUUID().toString(), new Target(id.value()),
                SYSTEM, store.attempt(id).customerId(), null, null);
        operations.execute(command, Void.class, context -> {
            PaymentAttempt attempt = store.attempt(id);
            if (attempt.status() != AttemptStatus.UNKNOWN || !attempt.dispatchedAt().equals(seenDispatchedAt)) {
                throw new NothingToDo("이미 처리한 결제다");
            }
            CollectionCase collection = store.collectionCase(attempt.receivableId());
            Receivable receivable = receivables.get(attempt.receivableId());
            PaymentMethod method = usableMethod(collection);
            boolean automaticButFinished = !attempt.direct() && collection.automatic() && rules.finished(receivable);
            if (collection.status() == CollectionStatus.STOPPED || automaticButFinished
                    || receivable.balance().compareTo(attempt.amount()) < 0
                    || method == null || !method.id().equals(attempt.paymentMethodId())) {
                throw new NothingToDo("다시 보낼 수 없다. 담당자가 확인할 때까지 미확인으로 둔다");
            }
            gate.requireOpen(context);
            store.save(context, "PAYMENT_RESENT", attempt, attempt.sentAgain(context.recordedAt()));
            return null;
        });
    }

    /** 응답, 웹훅, 조회, 담당자의 확인으로 알게 된 결과를 반영한다. 같은 결과가 몇 번 와도 한 번만 반영한다. */
    @TlaAction({"R03.Learn", "R04.Learn"})
    Learned learn(AttemptId id, Evidence evidence) {
        LocalDate occurredOn = null;
        if (evidence.result() instanceof Result.Succeeded succeeded) {
            occurredOn = BusinessTime.dateOf(succeeded.occurredAt());
        }
        record Request(UUID attemptId, String txnId, Money amount, Instant occurredAt, String proofRef) {
        }
        Object payload = evidence.result() instanceof Result.Succeeded s
                ? new Request(id.value(), s.txnId(), s.amount(), s.occurredAt(), evidence.proofRef())
                : new Request(id.value(), null, null, null, evidence.proofRef());
        var command = new OperationCommand(OperationType.RESOLVE_PAYMENT, evidence.requestKey(), payload, evidence.actor(),
                store.attempt(id).customerId(), occurredOn, evidence.reason());
        // 담당자의 확인은 결과를 모르는 결제에만 쓴다(Q02). 결제사의 결과는 언제 와도 따른다.
        boolean manual = !evidence.actor().equals(SYSTEM);
        var ignored = new Object() {
            Learned reason;
        };
        try {
            return operations.execute(command, Learned.class, context -> {
                PaymentAttempt attempt = store.attempt(id);
                if (manual && attempt.status() != AttemptStatus.UNKNOWN) {
                    throw new BusinessException(ErrorCode.INVALID_STATE, "결과를 모르는 결제만 확인할 수 있다");
                }
                Learned known = alreadyKnown(attempt, evidence.result());
                if (known != Learned.APPLIED) {
                    ignored.reason = known;
                    throw new NothingToDo("이미 결과가 있다");
                }
                switch (evidence.result()) {
                    case Result.Succeeded succeeded -> succeed(context, attempt, succeeded, evidence);
                    case Result.Declined declined -> fail(context, attempt, declined.failure());
                    default -> throw new IllegalArgumentException("결과가 아니다: " + evidence.result());
                }
                return Learned.APPLIED;
            });
        } catch (NothingToDo e) {
            return ignored.reason;
        }
    }

    private static Learned alreadyKnown(PaymentAttempt attempt, Result result) {
        if (result instanceof Result.Succeeded succeeded) {
            if (attempt.status() != AttemptStatus.SUCCEEDED) {
                return Learned.APPLIED;
            }
            return succeeded.txnId().equals(attempt.providerTxnId()) ? Learned.ALREADY : Learned.CONFLICT;
        }
        return switch (attempt.status()) {
            case DISPATCHING, UNKNOWN -> Learned.APPLIED;
            case FAILED -> Learned.ALREADY;
            default -> Learned.CONFLICT;
        };
    }

    /** 수납하고 남은 잔액까지 충당한다. 보내지 않았거나 실패로 알던 결제였으면 차이 건으로도 등록한다(Q03). */
    @TlaAction("R09.CardPays")
    private void succeed(OperationContext context, PaymentAttempt attempt, Result.Succeeded result, Evidence evidence) {
        ReceiptId receiptId = settle(context, attempt.receivableId(), attempt.customerId(), result, evidence.proofRef());
        store.save(context, "PAYMENT_SUCCEEDED", attempt, attempt.succeeded(result.txnId(), receiptId, context.recordedAt()));
        publishSuccess(context, attempt, result.amount());

        Set<DifferenceCategory> differences = EnumSet.noneOf(DifferenceCategory.class);
        if (!attempt.awaitingResult()) {
            // 같은 거래에서 수납했으므로 누락이 아니다. 누락으로 두면 복원 뒤 대조를 끝낼 수 없다.
            differences.add(DifferenceCategory.TIMING_DIFFERENCE);
        }
        if (!result.amount().equals(attempt.amount())) {
            differences.add(DifferenceCategory.AMOUNT_MISMATCH);
        }
        if (!differences.isEmpty()) {
            Money difference = result.amount().minus(attempt.amount());
            reconciliation.open(context, differences, "PaymentAttempt", attempt.id().value(), difference.zero() ? null : difference,
                    "내부 상태 " + attempt.status() + "인 결제가 승인된 것으로 확인됨. 요청 " + attempt.amount().amount()
                            + "원, 승인 " + result.amount().amount() + "원");
        }
        continueAfterSuccess(context, attempt, attempt.dispatchedAt() == null);
    }

    private ReceiptId settle(OperationContext context, ReceivableId id, CustomerId customer, Result.Succeeded result,
            String proofRef) {
        return settlement.settleConfirmedPayment(context, new NewReceipt(customer, NewReceipt.Method.CARD, provider.code(),
                provider.merchantId(), result.txnId(), null, proofRef, result.occurredAt(), result.amount()), id);
    }

    private void publishSuccess(OperationContext context, PaymentAttempt attempt, Money amount) {
        context.publish(event(EventType.PAYMENT_SUCCEEDED, attempt, amount,
                Map.of("balanceMinor", receivables.get(attempt.receivableId()).balance().amount())));
    }

    /** @param uncounted 보낸 줄 몰라서 횟수에 넣지 않은 결제인가 */
    private void continueAfterSuccess(OperationContext context, PaymentAttempt attempt, boolean uncounted) {
        Receivable receivable = receivables.get(attempt.receivableId());
        CollectionCase before = store.collectionCase(attempt.receivableId());
        CollectionCase collection = uncounted ? before.countedLate() : before;
        store.save(context, "COLLECTION_ATTEMPTED", before, collection);
        if (collection.status() == CollectionStatus.STOPPED || collection.status() == CollectionStatus.CLOSED) {
            return;
        }
        // 실패로 알던 결제가 뒤늦게 확인되는 사이 다음 결제를 보냈으면, 그 결과가 회수 상태를 정한다.
        boolean another = store.unresolvedAttempt(attempt.receivableId()).filter(PaymentAttempt::awaitingResult).isPresent();
        if (another) {
            return;
        }
        if (rules.finished(receivable)) {
            rules.close(context, collection);
        } else if (collection.awaitingResult()) {
            continueOrExhaust(context, collection);
        } else if (collection.remainingAttempts() <= 0) {
            store.save(context, "COLLECTION_EXHAUSTED", collection, collection.exhausted());
        }
    }

    /** 결제가 끝났는데 받을 돈이 남았다. 자동 일정이 있었으면 다음 결제일을 기다린다. */
    private boolean continueOrExhaust(OperationContext context, CollectionCase collection) {
        var next = collection.automatic()
                ? collection.nextSlot(rules.retryAfterDays(collection), rules.lastSentOn(collection.receivableId()))
                : Optional.<LocalDate>empty();
        if (next.isPresent()) {
            store.save(context, "COLLECTION_RETRY_SCHEDULED", collection, collection.waitingFor(next.get()));
            return true;
        }
        store.save(context, "COLLECTION_EXHAUSTED", collection, collection.exhausted());
        return false;
    }

    /** 확정 실패와 고객 안내 요청을 한 거래에 저장한다(R04-04). */
    @TlaAction("R04.Fail")
    private void fail(OperationContext context, PaymentAttempt attempt, FailureClass failure) {
        store.save(context, "PAYMENT_FAILED", attempt, attempt.failed(failure, context.recordedAt()));
        context.publish(event(EventType.PAYMENT_FAILED, attempt, attempt.amount(), Map.of("failureClass", failure.name())));
        if (attempt.direct()) {
            // 자동결제의 횟수와 예정일을 그대로 두고, 이 실패로 이용을 정지하지도 않는다(Q47).
            return;
        }

        CollectionCase collection = store.collectionCase(attempt.receivableId());
        if (!collection.awaitingResult()) {
            return;
        }
        Receivable receivable = receivables.get(attempt.receivableId());
        if (!receivable.balance().positive() || (collection.automatic() && rules.finished(receivable))) {
            rules.close(context, collection);
            return;
        }
        boolean automatic = collection.automatic();
        if (!continueOrExhaust(context, collection)) {
            if (automatic) {
                subscriptions.suspendForArrears(context, receivable.subscriptionId());
            }
            return;
        }
        PaymentMethod method = usableMethod(collection);
        boolean unchanged = method == null || method.id().equals(attempt.paymentMethodId());
        if (failure == FailureClass.METHOD_INVALID && unchanged) {
            CollectionCase scheduled = store.collectionCase(attempt.receivableId());
            store.save(context, "PAYMENT_METHOD_NEEDED", scheduled, scheduled.needsMethod());
        }
    }

    /** 수단이 바뀌기를 기다리던 회수의 마지막 재시도일이 지났으면 이용을 정지한다(Q46). */
    void suspendIfMethodWaitOver(ReceivableId id) {
        var command = new OperationCommand(OperationType.SUSPEND_SUBSCRIPTION, UUID.randomUUID().toString(),
                new Target(id.value()), SYSTEM, store.collectionCase(id).customerId(), null, null);
        operations.execute(command, Void.class, context -> {
            CollectionCase collection = store.collectionCase(id);
            if (rules.suspendIfMethodWaitOver(context, collection).equals(collection)) {
                throw new NothingToDo("정지할 때가 아니거나 이미 판단했다");
            }
            return null;
        });
    }

    /**
     * 복원으로 사라진 결제를 결제사에서 확인한 대로 수납으로 등록한다(Q48). 시도가 남아 있으면 그 결과로 반영하고,
     * 시도까지 사라졌으면 다시 만든다. 같은 순번을 다시 쓰지 않아야 다음 결제가 새 요청이 된다.
     *
     * @param lost     사라진 결제의 요청 번호. 채권까지 사라졌으면 이 채권의 번호가 아니다(Q56)
     * @param proofRef 그때 이 채권의 결제라는 증빙
     * @return 새로 등록했는가. 거짓이면 이미 수납에 반영돼 있다
     */
    @TlaAction("R08.RegisterLost")
    boolean registerLost(ReceivableId id, LostKey lost, Result.Succeeded result, String proofRef, String reason,
            String operationKey, Actor actor) {
        record Request(UUID receivableId, String lost, String txnId, Money amount, Instant occurredAt, String proofRef) {
        }
        record Registered(boolean created) {
        }
        String requestKey = lost.toString();
        var command = new OperationCommand(OperationType.RESOLVE_PAYMENT, operationKey,
                new Request(id.value(), requestKey, result.txnId(), result.amount(), result.occurredAt(), proofRef), actor,
                store.collectionCase(id).customerId(), BusinessTime.dateOf(result.occurredAt()), reason);
        String proof = "결제사 조회 " + requestKey + (proofRef == null || proofRef.isBlank() ? "" : ", " + proofRef);
        var evidence = new Evidence(result, actor, operationKey, proof, reason);
        try {
            return operations.execute(command, Registered.class, context -> {
                PaymentAttempt known = store.findAttempt(provider.code(), requestKey).orElse(null);
                if (known == null) {
                    recover(context, id, lost, result, evidence);
                    return new Registered(true);
                }
                if (!known.receivableId().equals(id)) {
                    throw new BusinessException(ErrorCode.INVALID_STATE, "이미 다른 채권에 등록한 결제다");
                }
                switch (alreadyKnown(known, result)) {
                    case APPLIED -> succeed(context, known, result, evidence);
                    case ALREADY -> throw new NothingToDo("이미 반영한 결제다");
                    case CONFLICT -> throw new BusinessException(ErrorCode.INVALID_STATE, "같은 요청이 다른 거래로 이미 수납돼 있다");
                }
                return new Registered(true);
            }).created();
        } catch (NothingToDo e) {
            return false;
        }
    }

    /** 누락은 대사가 차이 건으로 다루므로 여기서 따로 만들지 않는다. */
    private void recover(OperationContext context, ReceivableId id, LostKey lost, Result.Succeeded result, Evidence evidence) {
        CollectionCase collection = store.collectionCase(id);
        ReceiptId receipt = settle(context, id, collection.customerId(), result, evidence.proofRef());
        // 사라진 채권의 순번은 이 채권의 순번이 아니다. 그렇게 등록한 결제가 먼저 쓴 순번도 다시 쓸 수 없다.
        boolean usable = lost.receivableId().equals(id)
                && store.attemptsOf(id).stream().noneMatch(attempt -> attempt.attemptNo() == lost.attemptNo());
        int attemptNo = usable ? lost.attemptNo() : store.nextAttemptNo(id);
        PaymentAttempt attempt = PaymentAttempt.recovered(id, collection.customerId(), attemptNo, provider.code(),
                lost.toString(), result.amount(), result.txnId(), receipt, result.occurredAt(), context.recordedAt());
        store.insert(context, "PAYMENT_RECOVERED", attempt);
        publishSuccess(context, attempt, result.amount());
        continueAfterSuccess(context, attempt, true);
    }

    /** 다음 결제일을 기다리지 않는 회수에 받을 돈이 없어졌으면 닫는다. */
    void closeIfFinished(ReceivableId id) {
        var command = new OperationCommand(OperationType.STOP_COLLECTION, UUID.randomUUID().toString(), new Target(id.value()),
                SYSTEM, store.collectionCase(id).customerId(), null, null);
        operations.execute(command, Void.class, context -> {
            CollectionCase collection = store.collectionCase(id);
            boolean idle = collection.status() == CollectionStatus.NEEDS_METHOD || collection.status() == CollectionStatus.EXHAUSTED;
            if (!idle || !rules.finished(receivables.get(id))) {
                throw new NothingToDo("아직 받을 돈이 있다");
            }
            rules.close(context, collection);
            return null;
        });
    }

    private static DomainEvent event(EventType type, PaymentAttempt attempt, Money amount, Map<String, Object> more) {
        var payload = new LinkedHashMap<String, Object>(more);
        payload.put("customerId", attempt.customerId().toString());
        payload.put("receivableId", attempt.receivableId().toString());
        payload.put("amountMinor", amount.amount());
        payload.put("currency", "KRW");
        return new DomainEvent(type, attempt.id().value(), payload);
    }
}
