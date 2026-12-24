package com.example.subscription.finance.refund;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptLedger;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.ApprovedAction;
import com.example.subscription.finance.application.port.AuditEntry;
import com.example.subscription.finance.application.port.ExternalRequestGate;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.PaymentProvider;
import org.springframework.stereotype.Component;

/**
 * 승인받은 환불. 미충당 금액에서만 하고 채권은 줄이지 않는다(R07-03). 이미 충당된 돈은 감액이나 충당 취소로 먼저 풀려야 한다.
 * 여기서는 금액을 묶고 요청을 저장하기만 하고, 결제사에는 {@link RefundProcessor}가 트랜잭션 밖에서 보낸다.
 * 결제사를 거치지 않은 수납은 담당자가 송금한 뒤 {@link ManualRefunds}에 결과를 등록한다(Q43).
 */
@Component
class RefundAction implements ApprovedAction<RefundAction.Proposal> {

    record Proposal(ReceiptId receiptId, Money amount) {
    }

    private final ReceiptQueries receipts;
    private final ReceiptLedger ledger;
    private final RefundStore refunds;
    private final PaymentProvider provider;
    private final ExternalRequestGate gate;

    RefundAction(ReceiptQueries receipts, ReceiptLedger ledger, RefundStore refunds, PaymentProvider provider,
            ExternalRequestGate gate) {
        this.receipts = receipts;
        this.ledger = ledger;
        this.refunds = refunds;
        this.provider = provider;
        this.gate = gate;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.REFUND;
    }

    @Override
    public Class<Proposal> proposalType() {
        return Proposal.class;
    }

    @Override
    public void validate(OperationContext context, Proposal proposal) {
        Receipt receipt = receipts.get(proposal.receiptId());
        context.requireCustomer(receipt.customerId());
        if (!proposal.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "환불할 금액은 0보다 커야 한다");
        }
        if (!manual(receipt) && !(receipt.source().equals(provider.code())
                && receipt.sourceAccount().equals(provider.merchantId()))) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "지금 연결된 결제사의 결제가 아니다: " + receipt.source());
        }
        requireNotBlocked(proposal.receiptId());
        if (proposal.amount().compareTo(receipt.available()) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED,
                    "충당되지 않은 금액까지만 환불할 수 있다. 충당된 돈은 먼저 감액하거나 충당을 취소해야 한다");
        }
    }

    @Override
    public String observedState(Proposal proposal) {
        return receipts.get(proposal.receiptId()).observedState();
    }

    @Override
    @TlaAction("R07.RequestRefund")
    public void execute(OperationContext context, Proposal proposal) {
        ReceiptId receiptId = proposal.receiptId();
        requireNotBlocked(receiptId);
        Receipt receipt = receipts.get(receiptId);
        if (manual(receipt)) {
            // 실행하면 담당자가 바로 송금한다. 복원한 뒤 대조하기 전이면 이미 돌려준 돈일 수 있다(R08-06).
            gate.requireOpen(context);
        }
        var id = RefundId.newId();
        refunds.insert(context, id, receiptId, receipt.customerId(), proposal.amount(),
                manual(receipt) ? Refund.MANUAL : provider.code(), id.toString());
        ledger.reserveRefund(context, receiptId, id, proposal.amount());
        context.audit(new AuditEntry("REFUND_REQUESTED", "Refund", id.value(), null, refunds.get(id), context.today()));
    }

    private static boolean manual(Receipt receipt) {
        return receipt.method() != NewReceipt.Method.CARD;
    }

    private void requireNotBlocked(ReceiptId id) {
        if (refunds.sendBlocked(id)) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "반영하지 못한 차지백이나 강제 취소가 있는 수납이다. 차이 건을 먼저 확인해야 한다");
        }
    }
}
