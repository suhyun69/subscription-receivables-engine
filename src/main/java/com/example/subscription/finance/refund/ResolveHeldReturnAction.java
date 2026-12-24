package com.example.subscription.finance.refund;

import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger.Return;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.ApprovedAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.refund.HeldReturns.HeldReturn;
import com.example.subscription.finance.refund.HeldReturns.Resolution;
import org.springframework.stereotype.Component;

/** 반영하지 못한 차지백이나 강제 취소를 담당자가 조사한 뒤 승인받아 반영하거나, 금액은 두고 환불 차단만 푼다(Q49). */
@Component
class ResolveHeldReturnAction implements ApprovedAction<ResolveHeldReturnAction.Proposal> {

    /** @param returnTxnId 반환의 외부 거래 번호 */
    record Proposal(ReceiptId receiptId, String returnTxnId, Resolution resolution) {
    }

    private final HeldReturns held;
    private final ReceiptQueries receipts;
    private final ForcedReturns forcedReturns;

    ResolveHeldReturnAction(HeldReturns held, ReceiptQueries receipts, ForcedReturns forcedReturns) {
        this.held = held;
        this.receipts = receipts;
        this.forcedReturns = forcedReturns;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.RESOLVE_HELD_RETURN;
    }

    @Override
    public Class<Proposal> proposalType() {
        return Proposal.class;
    }

    @Override
    public void validate(OperationContext context, Proposal proposal) {
        Receipt receipt = receipts.get(proposal.receiptId());
        context.requireCustomer(receipt.customerId());
        if (proposal.resolution() == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "반영할지 차단만 풀지 정해야 한다");
        }
        HeldReturn found = held.get(proposal.receiptId(), proposal.returnTxnId());
        if (found.resolution() != null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 처리한 차지백이나 강제 취소다");
        }
        if (proposal.resolution() == Resolution.REFLECT
                && found.amount().compareTo(ForcedReturns.usable(receipt)) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "쓸 수 있는 금액과 충당액을 더한 것보다 많아 반영할 수 없다");
        }
    }

    @Override
    public String observedState(Proposal proposal) {
        return receipts.get(proposal.receiptId()).observedState() + ",resolution="
                + held.get(proposal.receiptId(), proposal.returnTxnId()).resolution();
    }

    @Override
    public void execute(OperationContext context, Proposal proposal) {
        HeldReturn found = held.get(proposal.receiptId(), proposal.returnTxnId());
        if (proposal.resolution() == Resolution.REFLECT) {
            forcedReturns.apply(context, found.receiptId(),
                    new Return(found.kind(), found.amount(), found.source(), found.txnId(), null, found.occurredAt()));
        }
        held.resolve(context, found, proposal.resolution());
        context.audit(new AuditEntry("FORCED_RETURN_RESOLVED", "Receipt", found.receiptId().value(), found,
                held.get(proposal.receiptId(), proposal.returnTxnId()), context.today()));
    }
}
