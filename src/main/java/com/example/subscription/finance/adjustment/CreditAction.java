package com.example.subscription.finance.adjustment;

import com.example.subscription.billing.application.port.BillingCommands;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.ReceivableEvents;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.finance.application.port.Settlement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/** 감액. 확정한 청구서는 그대로 두고 차감 문서와 거래를 더한다. 풀린 돈은 미충당으로 남고 환불은 따로 요청한다. */
@Component
class CreditAction implements AdjustmentAction<CreditAction.Credit> {

    /** @param amount 줄일 금액 */
    record Credit(ReceivableId receivableId, Money amount) {
    }

    private final ReceivableQueries receivables;
    private final ReceivableLedger ledger;
    private final BillingCommands billing;
    private final ExcessRelease excess;
    private final Settlement settlement;

    CreditAction(ReceivableQueries receivables, ReceivableLedger ledger, BillingCommands billing, ExcessRelease excess,
            Settlement settlement) {
        this.receivables = receivables;
        this.ledger = ledger;
        this.billing = billing;
        this.excess = excess;
        this.settlement = settlement;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.CREDIT;
    }

    @Override
    public Class<Credit> proposalType() {
        return Credit.class;
    }

    @Override
    public void validate(OperationContext context, Credit proposal) {
        context.requireCustomer(receivables.get(proposal.receivableId()).customerId());
        if (!proposal.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "감액할 금액은 0보다 커야 한다");
        }
        effect(proposal);
    }

    @Override
    public String observedState(Credit proposal) {
        return receivables.get(proposal.receivableId()).observedState();
    }

    @Override
    public AdjustmentEffect effect(Credit proposal) {
        Receivable receivable = receivables.get(proposal.receivableId());
        if (proposal.amount().compareTo(receivable.principal()) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "순확정액보다 많이 감액할 수 없다");
        }
        return AdjustmentEffect.reducePrincipal(receivable, receivable.principal().minus(proposal.amount()));
    }

    @Override
    @TlaAction({"R02.Credit", "R07.RunCredit"})
    public void execute(OperationContext context, Credit proposal) {
        ReceivableId id = proposal.receivableId();
        Receivable before = receivables.get(id);
        excess.release(context, effect(proposal));
        Invoice note = billing.addCreditNote(context, before.cycleId(), proposal.amount(), context.reason());
        ledger.post(context, id, NewMovement.ofInvoice(MovementKind.CREDIT, proposal.amount(), note.id()));
        if (before.balance().positive()) {
            settlement.restoreIfCleared(context, before.subscriptionId());
        }
        ReceivableEvents.adjusted(context, Adjustment.CREDIT, before, receivables.get(id));
    }
}
