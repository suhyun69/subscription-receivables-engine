package com.example.subscription.finance.refund;

import java.util.stream.Collectors;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.ApprovedAction;
import com.example.subscription.finance.application.port.OperationContext;
import org.springframework.stereotype.Component;

/**
 * 잘못 등록한 입금의 수납 취소(Q44). 충당을 모두 풀고 받은 돈 전액을 취소로 기록한다. 원래 수납과 충당 기록은 남는다.
 * 되살아난 채권은 자동으로 결제하거나 이용정지하지 않는다.
 */
@Component
class ReverseReceiptAction implements ApprovedAction<ReverseReceiptAction.Proposal> {

    record Proposal(ReceiptId receiptId) {
    }

    private final ReceiptQueries receipts;
    private final ReceiptLedger ledger;
    private final AllocationRelease allocations;

    ReverseReceiptAction(ReceiptQueries receipts, ReceiptLedger ledger, AllocationRelease allocations) {
        this.receipts = receipts;
        this.ledger = ledger;
        this.allocations = allocations;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.REVERSE_RECEIPT;
    }

    @Override
    public Class<Proposal> proposalType() {
        return Proposal.class;
    }

    @Override
    public void validate(OperationContext context, Proposal proposal) {
        Receipt receipt = receipts.get(proposal.receiptId());
        context.requireCustomer(receipt.customerId());
        if (receipt.method() == NewReceipt.Method.CARD) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "카드 수납은 취소할 수 없다. 결제사로 환불해야 한다");
        }
        if (receipt.reserved().positive() || receipt.returned().positive()) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "환불하려고 묶었거나 이미 돌려준 금액이 있는 수납은 취소할 수 없다");
        }
    }

    /** 충당액의 합이 같아도 다른 채권으로 옮겼으면 되살아날 채권이 달라진다. */
    @Override
    public String observedState(Proposal proposal) {
        String allocated = receipts.allocationsOf(proposal.receiptId()).stream()
                .filter(allocation -> allocation.effective().positive())
                .map(allocation -> allocation.id() + "=" + allocation.effective().amount())
                .collect(Collectors.joining("+"));
        return receipts.get(proposal.receiptId()).observedState() + ",allocations=" + allocated;
    }

    @Override
    @TlaAction({"R03.CancelReceipt", "R07.CancelReceipt"})
    public void execute(OperationContext context, Proposal proposal) {
        ReceiptId id = proposal.receiptId();
        allocations.release(context, id, receipts.get(id).allocated());
        ledger.cancel(context, id);
    }
}
