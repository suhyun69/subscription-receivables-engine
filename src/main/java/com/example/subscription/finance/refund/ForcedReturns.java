package com.example.subscription.finance.refund;

import java.time.Instant;
import java.util.Set;

import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptLedger.Return;
import com.example.subscription.collections.application.port.ReceiptLedger.ReturnKind;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.reconciliation.application.port.DifferenceCategory;
import com.example.subscription.reconciliation.application.port.ReconciliationCases;
import org.springframework.stereotype.Service;

/** 결제사가 확인해 준 차지백과 강제 취소. 돈은 이미 나갔으므로 충당을 풀어 채권을 되살린다(Q09). */
@Service
class ForcedReturns {

    private static final Actor WORKER = Actor.system("refund");

    private final Operations operations;
    private final ReceiptQueries receipts;
    private final ReceiptLedger ledger;
    private final AllocationRelease allocations;
    private final HeldReturns held;
    private final ReconciliationCases cases;

    ForcedReturns(Operations operations, ReceiptQueries receipts, ReceiptLedger ledger,
            AllocationRelease allocations, HeldReturns held, ReconciliationCases cases) {
        this.operations = operations;
        this.receipts = receipts;
        this.ledger = ledger;
        this.allocations = allocations;
        this.held = held;
        this.cases = cases;
    }

    enum Reflection {
        REFLECTED,
        /** 내부 금액과 맞지 않아 반영하지 않고 차이 건으로 등록했다. */
        HELD
    }

    private record Content(ReceiptId receiptId, ReturnKind kind, Money amount) {
    }

    /** 같은 외부 거래는 몇 번을, 동시에 알려 와도 한 번만 반영한다. */
    Reflection reflect(ReceiptId receiptId, ReturnKind kind, Money amount, String source, String txnId, Instant occurredAt) {
        Receipt receipt = receipts.get(receiptId);
        var content = new Content(receiptId, kind, amount);
        String reason = kind == ReturnKind.CHARGEBACK ? "차지백 확인" : "결제사의 강제 취소 확인";
        try {
            return operations.execute(new OperationCommand(OperationType.RECORD_CHARGEBACK, "forced-return:" + source + ":" + txnId,
                    content, WORKER, receipt.customerId(), BusinessTime.dateOf(occurredAt), reason), Reflection.class,
                    context -> reflect(context, content, source, txnId, occurredAt));
        } catch (BusinessException e) {
            if (e.code() != ErrorCode.INVALID_STATE && e.code() != ErrorCode.IDEMPOTENCY_CONFLICT) {
                throw e;
            }
            // 같은 거래 번호가 다른 내용으로 이미 반영됐다. 반영하던 거래는 취소됐으므로 차이 건만 따로 남긴다.
            return operations.execute(new OperationCommand(OperationType.RECORD_CHARGEBACK,
                    "forced-return-conflict:" + source + ":" + txnId + ":" + kind + ":" + amount.amount(), content, WORKER,
                    receipt.customerId(), null, reason), Reflection.class,
                    context -> open(context, "FORCED_RETURN_CONFLICT", content, DifferenceCategory.DUPLICATE, null,
                            e.getMessage() + ". 결제사 거래: " + txnId));
        }
    }

    private Reflection reflect(OperationContext context, Content content, String source, String txnId, Instant occurredAt) {
        ReceiptId id = content.receiptId();
        Receipt receipt = receipts.get(id);
        Money usable = usable(receipt);
        if (content.amount().compareTo(usable) > 0) {
            held.hold(context, id, content.kind(), content.amount(), source, txnId, occurredAt);
            return open(context, "FORCED_RETURN_HELD", content, DifferenceCategory.AMOUNT_MISMATCH,
                    content.amount().minus(usable), "반환된 금액이 이미 돌려준 돈과 환불하려고 묶은 돈을 뺀 나머지보다 많다. 결제사 거래: " + txnId);
        }
        apply(context, id, new Return(content.kind(), content.amount(), source, txnId, null, occurredAt));
        return Reflection.REFLECTED;
    }

    /** 강제로 나간 돈을 반영할 수 있는 한도. 환불하려고 묶은 돈은 빠진다. */
    static Money usable(Receipt receipt) {
        return receipt.available().plus(receipt.allocated());
    }

    /** 쓸 수 있는 금액에서 먼저 빼고, 모자라면 이 수납의 최근 충당부터 푼다(Q05). {@link #usable}을 넘지 않아야 한다. */
    @TlaAction("R07.Chargeback")
    void apply(OperationContext context, ReceiptId id, Return forced) {
        allocations.release(context, id, forced.amount().minus(receipts.get(id).available()));
        if (!ledger.confirmReturn(context, id, forced)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 반영된 반환 거래다");
        }
    }

    private Reflection open(OperationContext context, String action, Content content, DifferenceCategory category,
            Money difference, String detail) {
        cases.open(context, Set.of(category), "Receipt", content.receiptId().value(), difference, detail);
        context.audit(new AuditEntry(action, "Receipt", content.receiptId().value(), null, content, context.today()));
        return Reflection.HELD;
    }
}
