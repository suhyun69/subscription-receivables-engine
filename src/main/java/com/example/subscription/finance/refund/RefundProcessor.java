package com.example.subscription.finance.refund;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptLedger.Return;
import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.DomainEvent;
import com.example.subscription.finance.application.port.EventType;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.OperationWork;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.port.PaymentProvider;
import com.example.subscription.payment.application.port.PaymentProvider.RefundRequest;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 묶어 둔 환불을 결제사에 보내고 결과를 반영한다. 결제사는 트랜잭션 밖에서 부른다.
 *
 * <p>보내기로 먼저 저장하고 보내므로 어디서 죽어도 결과를 모르는 환불로 남고, 언제나 처음과 같은 요청 번호로만
 * 확인하거나 다시 보낸다. 결과가 확인될 때까지 금액을 묶어 둔다(R07-08).
 */
@Service
public class RefundProcessor {

    private static final Logger log = LoggerFactory.getLogger(RefundProcessor.class);
    private static final Actor WORKER = Actor.system("refund");

    /** 보내기로 저장한 뒤 이만큼 지나도 결과가 없으면 보내던 프로세스가 죽은 것으로 보고 결과를 확인한다. */
    static final Duration RESPONSE_LIMIT = Duration.ofMinutes(5);

    private final Operations operations;
    private final RefundStore refunds;
    private final ReceiptLedger ledger;
    private final ReceiptQueries receipts;
    private final PaymentProvider provider;
    private final ExternalRequestGate gate;
    private final ReconciliationCases cases;
    private final BusinessTime time;

    RefundProcessor(Operations operations, RefundStore refunds, ReceiptLedger ledger, ReceiptQueries receipts,
            PaymentProvider provider, ExternalRequestGate gate, ReconciliationCases cases, BusinessTime time) {
        this.operations = operations;
        this.refunds = refunds;
        this.ledger = ledger;
        this.receipts = receipts;
        this.provider = provider;
        this.gate = gate;
        this.cases = cases;
        this.time = time;
    }

    /** 승인받은 환불을 보낸다. 여러 프로세스가 함께 돌려도 된다. */
    @Scheduled(fixedDelay = 10, timeUnit = TimeUnit.SECONDS)
    public void sendRequested() {
        if (gate.isOpen()) {
            each(refunds.toSend(provider.code()), this::send);
        }
    }

    /** 결과를 모르는 환불을 조회한다. 외부 요청이 멈춰 있어도 조회와 반영은 한다. */
    @Scheduled(fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    public void checkUnresolved() {
        each(refunds.sentBefore(provider.code(), time.now().minus(RESPONSE_LIMIT)), this::markUnknown);
        each(refunds.unknown(provider.code()), this::check);
    }

    private interface Step {
        void run(Refund refund);
    }

    /** 한 환불의 실패는 다른 환불에 번지지 않는다. */
    private void each(List<RefundId> ids, Step step) {
        for (RefundId id : ids) {
            try {
                step.run(refunds.get(id));
            } catch (BusinessException e) {
                if (e.code() == ErrorCode.VERSION_CONFLICT) {
                    log.debug("다른 프로세스가 먼저 처리했다: {}", id);
                } else {
                    log.error("환불을 처리하지 못했다: {}", id, e);
                }
            } catch (RuntimeException e) {
                log.error("환불을 처리하지 못했다: {}", id, e);
            }
        }
    }

    private void check(Refund refund) {
        Result result = provider.findRefund(refund.requestKey());
        if (!(result instanceof Result.NotReceived)) {
            apply(refund, result);
        } else if (gate.isOpen() && !refund.sendBlocked()) {
            send(refund);
        }
    }

    private void send(Refund seen) {
        Refund claimed = claim(seen);
        String originalTxnId = receipts.get(claimed.receiptId()).externalTxnId();
        apply(claimed, provider.refund(new RefundRequest(claimed.requestKey(), originalTxnId, claimed.amount())));
    }

    /**
     * 보내기로 저장한다. 같은 환불을 여러 프로세스가 집으면 하나만 성공하고 나머지는 {@link ErrorCode#VERSION_CONFLICT}다.
     *
     * @param seen 보내기로 판단할 때 읽은 환불. 결제사가 받은 적이 없다고 확인한 환불이면 {@code UNKNOWN}이다
     */
    Refund claim(Refund seen) {
        record Claim(RefundId refundId) {
        }
        // 다시 보낼 수도 있어 번호를 매번 새로 만든다. 중복은 저장된 상태로 막는다.
        return run(OperationType.DISPATCH_REFUND, "refund-dispatch:" + seen.id() + ":" + UUID.randomUUID(), seen,
                new Claim(seen.id()), null, Refund.class, context -> {
                    Refund before = unchanged(seen);
                    if (before.status() != RefundStatus.REQUESTED && before.status() != RefundStatus.UNKNOWN) {
                        throw changed();
                    }
                    if (before.sendBlocked()) {
                        throw new BusinessException(ErrorCode.INVALID_STATE, "반영하지 못한 차지백이나 강제 취소가 있어 보내지 않는다");
                    }
                    gate.requireOpen(context);
                    refunds.dispatching(seen.id(), context.recordedAt());
                    return audited(context, "REFUND_DISPATCHING", before);
                });
    }

    /** 결제사가 알려 준 결과를 반영한다. 같은 결과를 여러 번 반영해도 한 번만 바뀐다. */
    void apply(Refund refund, Result result) {
        switch (result) {
            case Result.Succeeded succeeded -> confirm(refund, succeeded);
            case Result.Declined declined -> reject(refund, declined);
            case Result.Unknown unknown -> {
                if (refund.status() == RefundStatus.DISPATCHING) {
                    markUnknown(refund);
                }
            }
            case Result.NotReceived notReceived -> { }
        }
    }

    /** 묶은 금액은 그대로 둔다. 시간이 지났다고 실패로 보지 않는다. */
    @TlaAction("R07.RefundTimeout")
    private void markUnknown(Refund seen) {
        record Timeout(RefundId refundId) {
        }
        run(OperationType.RESOLVE_REFUND, "refund-unknown:" + seen.id() + ":" + UUID.randomUUID(), seen,
                new Timeout(seen.id()), null, Refund.class, context -> {
                    Refund before = unchanged(seen);
                    refunds.unknown(seen.id());
                    return audited(context, "REFUND_UNKNOWN", before);
                });
    }

    /** 확정 실패면 묶은 금액을 푼다. 이미 성공한 환불은 실패로 덮어쓰지 않는다. */
    @TlaAction("R07.RefundRejected")
    private void reject(Refund refund, Result.Declined declined) {
        if (!refunds.get(refund.id()).status().unresolved()) {
            return;
        }
        record Rejection(RefundId refundId) {
        }
        run(OperationType.RESOLVE_REFUND, "refund-rejected:" + refund.id(), refund, new Rejection(refund.id()), null,
                Refund.class, context -> {
                    if (!refunds.get(refund.id()).status().unresolved()) {
                        throw changed();
                    }
                    return fail(context, refund.id(), declined.failure() + ": " + declined.message());
                });
    }

    /** 돌려주지 못했고 앞으로도 나가지 않을 환불의 금액을 푼다. 결과가 확정되지 않은 환불에만 부른다. */
    Refund fail(OperationContext context, RefundId id, String reason) {
        Refund before = refunds.get(id);
        ledger.releaseRefund(context, before.receiptId(), id, before.amount());
        refunds.failed(id, reason, context.recordedAt());
        publish(context, EventType.REFUND_FAILED, before);
        return audited(context, "REFUND_FAILED", before);
    }

    private record Confirmation(RefundId refundId, String txnId, Money amount) {
    }

    @TlaAction("R07.RefundConfirmed")
    private void confirm(Refund refund, Result.Succeeded succeeded) {
        Refund current = refunds.get(refund.id());
        if (current.status() == RefundStatus.SUCCEEDED && succeeded.txnId().equals(current.providerTxnId())) {
            return;
        }
        var content = new Confirmation(refund.id(), succeeded.txnId(), succeeded.amount());
        try {
            run(OperationType.RESOLVE_REFUND, "refund-confirmed:" + refund.id() + ":" + succeeded.txnId(), refund, content,
                    BusinessTime.dateOf(succeeded.occurredAt()), Refund.class, context -> confirm(context, refund.id(), succeeded, null));
        } catch (BusinessException e) {
            if (e.code() != ErrorCode.INVALID_STATE) {
                throw e;
            }
            // 반영하던 거래는 모두 취소됐다. 차이 건만 따로 남긴다. 번호가 같아 여러 번 확인해도 하나다.
            run(OperationType.RESOLVE_REFUND, "refund-conflict:" + refund.id() + ":" + succeeded.txnId(), refund, content,
                    null, Refund.class, context -> difference(context, refunds.get(refund.id()), succeeded,
                            DifferenceCategory.DUPLICATE, null, e.getMessage()));
        }
    }

    /**
     * 돈이 나갔음을 확인한 환불을 확정한다. 담당자가 송금한 환불도 같은 규칙을 따른다.
     *
     * @param proofRef 담당자가 송금한 환불의 증빙. 결제사로 환불했으면 {@code null}
     */
    Refund confirm(OperationContext context, RefundId id, Result.Succeeded succeeded, String proofRef) {
        Refund before = refunds.get(id);
        if (before.status() == RefundStatus.SUCCEEDED) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 다른 거래로 끝난 환불이다");
        }
        if (!succeeded.amount().equals(before.amount())) {
            return difference(context, before, succeeded, DifferenceCategory.AMOUNT_MISMATCH,
                    succeeded.amount().minus(before.amount()), "요청한 금액과 환불된 금액이 다르다");
        }
        if (before.status() == RefundStatus.FAILED) {
            if (!reserveAgain(context, before, succeeded)) {
                return before;
            }
        }
        if (!ledger.confirmReturn(context, before.receiptId(), new Return(ReturnKind.REFUND, before.amount(),
                receipts.get(before.receiptId()).source(), succeeded.txnId(), id, succeeded.occurredAt()))) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 반영된 반환 거래다");
        }
        refunds.succeeded(id, succeeded.txnId(), proofRef, context.recordedAt());
        publish(context, EventType.REFUND_SUCCEEDED, before);
        return audited(context, "REFUND_SUCCEEDED", before);
    }

    /**
     * 실패로 확정해 금액을 풀었는데 돈이 나갔다. 풀린 돈이 남아 있을 때만 다시 묶고, 어느 쪽이든 차이 건을 남긴다(Q51).
     *
     * @return 다시 묶었으면 참. 이미 썼으면 금액을 바꾸지 않고 거짓
     */
    @TlaAction("R07.RefundSucceedsLate")
    private boolean reserveAgain(OperationContext context, Refund failed, Result.Succeeded succeeded) {
        if (receipts.get(failed.receiptId()).available().compareTo(failed.amount()) < 0) {
            difference(context, failed, succeeded, DifferenceCategory.MISSING, failed.amount(),
                    "실패로 확정한 환불이 성공했는데 풀린 금액을 이미 썼다");
            return false;
        }
        ledger.reserveRefund(context, failed.receiptId(), failed.id(), failed.amount());
        difference(context, failed, succeeded, DifferenceCategory.TIMING_DIFFERENCE, null, "실패로 확정한 환불이 나중에 성공했다");
        return true;
    }

    /** 내부 금액과 맞지 않는 결과다. 환불과 묶은 금액은 그대로 두고 담당자가 확인하게 한다(TD-10.3). */
    private Refund difference(OperationContext context, Refund refund, Result.Succeeded succeeded, DifferenceCategory category,
            Money amount, String detail) {
        cases.open(context, Set.of(category), "Refund", refund.id().value(), amount,
                detail + (refund.manual() ? ". 송금 거래: " : ". 결제사 거래: ") + succeeded.txnId());
        context.audit(new AuditEntry("REFUND_DIFFERENCE", "Refund", refund.id().value(), refund,
                new Confirmation(refund.id(), succeeded.txnId(), succeeded.amount()), context.today()));
        return refund;
    }

    private <T> T run(OperationType type, String key, Refund refund, Object content, LocalDate occurredOn, Class<T> resultType,
            OperationWork<T> work) {
        return operations.execute(new OperationCommand(type, key, content, WORKER, refund.customerId(), occurredOn, null),
                resultType, work);
    }

    /** 고객 락을 잡은 뒤 다시 읽는다. 판단한 뒤에 다른 처리가 먼저 끝났으면 거부한다. */
    private Refund unchanged(Refund seen) {
        Refund now = refunds.get(seen.id());
        if (now.status() != seen.status() || !Objects.equals(now.dispatchedAt(), seen.dispatchedAt())) {
            throw changed();
        }
        return now;
    }

    private static BusinessException changed() {
        return new BusinessException(ErrorCode.VERSION_CONFLICT, "그 사이에 다른 처리가 환불의 상태를 바꿨다");
    }

    private Refund audited(OperationContext context, String action, Refund before) {
        Refund after = refunds.get(before.id());
        context.audit(new AuditEntry(action, "Refund", after.id().value(), before, after, context.occurredOn()));
        return after;
    }

    private static void publish(OperationContext context, EventType type, Refund refund) {
        context.publish(new DomainEvent(type, refund.id().value(), Map.of("customerId", refund.customerId().toString(),
                "receiptId", refund.receiptId().toString(), "amountMinor", refund.amount().amount(), "currency", "KRW")));
    }
}
