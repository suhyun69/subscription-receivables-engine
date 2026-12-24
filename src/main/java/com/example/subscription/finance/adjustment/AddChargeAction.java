package com.example.subscription.finance.adjustment;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/** 운영자의 추가 청구(Q41). 확정한 청구서는 그대로 두고 추가 청구 문서와 거래를 더한다. */
@Component
class AddChargeAction implements AdjustmentAction<AddChargeAction.Charge> {

    /** @param amount 더 청구할 금액 */
    record Charge(ReceivableId receivableId, Money amount) {
    }

    private final ReceivableQueries receivables;
    private final AdditionalCharge charges;

    AddChargeAction(ReceivableQueries receivables, AdditionalCharge charges) {
        this.receivables = receivables;
        this.charges = charges;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.ADD_CHARGE;
    }

    @Override
    public Class<Charge> proposalType() {
        return Charge.class;
    }

    @Override
    public void validate(OperationContext context, Charge proposal) {
        context.requireCustomer(receivables.get(proposal.receivableId()).customerId());
        if (!proposal.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "추가 청구할 금액은 0보다 커야 한다");
        }
        effect(proposal);
    }

    @Override
    public String observedState(Charge proposal) {
        return charges.observedState(proposal.receivableId());
    }

    @Override
    public AdjustmentEffect effect(Charge proposal) {
        return charges.effect(proposal.receivableId(), proposal.amount());
    }

    @Override
    public void execute(OperationContext context, Charge proposal) {
        charges.charge(context, proposal.receivableId(), proposal.amount(), "추가 청구", Adjustment.ADD_CHARGE,
                note -> NewMovement.ofInvoice(MovementKind.ADD_CHARGE, proposal.amount(), note));
    }
}
