package com.example.subscription.finance.refund;

import java.time.Instant;

import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationCommand;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.OperationType;
import com.example.subscription.finance.application.port.Operations;
import com.example.subscription.payment.application.port.PaymentProvider.Result;
import org.springframework.stereotype.Service;

/**
 * 담당자가 직접 송금한 환불의 결과 등록(Q43). 등록하기 전에는 돌려준 것으로 보지 않고 금액을 묶어 둔다. 외부 요청이 멈춰
 * 있어도 이미 송금한 결과는 등록할 수 있다.
 */
@Service
class ManualRefunds {

    private final Operations operations;
    private final RefundStore refunds;
    private final RefundProcessor processor;
    private final ReceiptQueries receipts;

    ManualRefunds(Operations operations, RefundStore refunds, RefundProcessor processor, ReceiptQueries receipts) {
        this.operations = operations;
        this.refunds = refunds;
        this.processor = processor;
        this.receipts = receipts;
    }

    /**
     * 송금한 결과를 등록해 환불을 확정한다. 같은 송금 거래번호를 다시 등록하면 아무것도 바꾸지 않는다. 송금하지 못했다고
     * 등록한 뒤라면 풀린 돈이 남아 있을 때만 확정하고 차이 건을 남긴다(Q51).
     *
     * @param transferTxnId 송금 거래번호
     */
    @TlaAction("R07.RefundConfirmed")
    Refund transferred(RefundId id, String transferTxnId, String proofRef, Instant transferredAt, String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        if (blank(transferTxnId) || blank(proofRef) || transferredAt == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "송금 거래번호와 증빙, 송금한 시각을 모두 적어야 한다");
        }
        Refund refund = manual(id);
        if (transferredAt.isBefore(receipts.get(refund.receiptId()).receivedAt())) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "받기 전에 돌려줄 수는 없다. 송금한 시각을 확인해야 한다");
        }
        record Transfer(RefundId refundId, String transferTxnId, String proofRef, Instant transferredAt) {
        }
        var command = new OperationCommand(OperationType.RESOLVE_REFUND, requestKey,
                new Transfer(id, transferTxnId, proofRef, transferredAt), actor, refund.customerId(),
                BusinessTime.dateOf(transferredAt), null);
        return operations.execute(command, Refund.class, context -> {
            Refund before = refunds.get(id);
            if (before.status() == RefundStatus.SUCCEEDED && transferTxnId.equals(before.providerTxnId())) {
                return repeated(context, before);
            }
            return processor.confirm(context, id, new Result.Succeeded(transferTxnId, before.amount(), transferredAt), proofRef);
        });
    }

    /** 송금하지 못했음을 등록해 묶은 금액을 푼다. 이미 확정한 환불은 실패로 덮어쓰지 않는다. */
    @TlaAction("R07.RefundRejected")
    Refund failed(RefundId id, String failureReason, String requestKey, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
        if (blank(failureReason)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "송금하지 못한 사유를 적어야 한다");
        }
        record Failure(RefundId refundId, String failureReason) {
        }
        var command = new OperationCommand(OperationType.RESOLVE_REFUND, requestKey, new Failure(id, failureReason), actor,
                manual(id).customerId(), null, failureReason);
        return operations.execute(command, Refund.class, context -> {
            if (!refunds.get(id).status().unresolved()) {
                throw new BusinessException(ErrorCode.INVALID_STATE, "이미 결과를 등록한 환불이다");
            }
            return processor.fail(context, id, failureReason);
        });
    }

    /** 이력이 없는 거래는 저장되지 않는다. 다시 등록한 사실만 남긴다. */
    private static Refund repeated(OperationContext context, Refund refund) {
        context.audit(new AuditEntry("REFUND_RESULT_REPEATED", "Refund", refund.id().value(), refund, refund, context.occurredOn()));
        return refund;
    }

    private Refund manual(RefundId id) {
        Refund refund = refunds.get(id);
        if (!refund.manual()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "결제사로 보내는 환불의 결과는 직접 등록할 수 없다");
        }
        return refund;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
