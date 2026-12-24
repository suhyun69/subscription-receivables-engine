package com.example.subscription.finance.adjustment;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.ReceivableEvents;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/**
 * 상각 취소. 잘못한 상각을 고치거나, 상각한 뒤 들어온 돈을 충당하기 전에 미수잔액을 되살린다(Q23).
 * 충당은 이어서 따로 하고, 중단한 자동 회수는 다시 시작하지 않는다.
 */
@Component
class ReverseWriteOffAction implements AdjustmentAction<ReverseWriteOffAction.WriteOffReversal> {

    /** @param writeOff 되돌릴 상각 거래 */
    record WriteOffReversal(ReceivableId receivableId, MovementId writeOff, Money amount) {
    }

    private final ReceivableQueries receivables;
    private final ReceivableLedger ledger;
    private final ExcessRelease excess;

    ReverseWriteOffAction(ReceivableQueries receivables, ReceivableLedger ledger, ExcessRelease excess) {
        this.receivables = receivables;
        this.ledger = ledger;
        this.excess = excess;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.REVERSE_WRITE_OFF;
    }

    @Override
    public Class<WriteOffReversal> proposalType() {
        return WriteOffReversal.class;
    }

    @Override
    public void validate(OperationContext context, WriteOffReversal proposal) {
        context.requireCustomer(receivables.get(proposal.receivableId()).customerId());
        if (!proposal.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "되돌릴 금액은 0보다 커야 한다");
        }
        boolean exists = receivables.movements(proposal.receivableId()).stream().anyMatch(movement ->
                movement.id().equals(proposal.writeOff()) && movement.kind() == MovementKind.WRITE_OFF);
        if (!exists) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "이 채권의 상각 거래를 찾을 수 없다");
        }
        effect(proposal);
    }

    /** 채권의 상각액이 같아도 이 상각에서 남은 금액은 다를 수 있다. */
    @Override
    public String observedState(WriteOffReversal proposal) {
        return receivables.get(proposal.receivableId()).observedState() + ",left=" + left(proposal).amount();
    }

    @Override
    public AdjustmentEffect effect(WriteOffReversal proposal) {
        Receivable receivable = receivables.get(proposal.receivableId());
        if (proposal.amount().compareTo(left(proposal)) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "이 상각에서 남은 금액보다 많이 되돌릴 수 없다");
        }
        return AdjustmentEffect.changeWriteOff(receivable, receivable.writtenOff().minus(proposal.amount()));
    }

    @Override
    @TlaAction("R07.ReverseWriteOff")
    public void execute(OperationContext context, WriteOffReversal proposal) {
        ReceivableId id = proposal.receivableId();
        Receivable before = receivables.get(id);
        ledger.post(context, id, NewMovement.reverseWriteOff(proposal.amount(), proposal.writeOff()));
        ReceivableEvents.adjusted(context, Adjustment.REVERSE_WRITE_OFF, before, receivables.get(id));
    }

    private Money left(WriteOffReversal proposal) {
        return excess.writeOffsLeft(proposal.receivableId()).stream()
                .filter(writeOff -> writeOff.id().equals(proposal.writeOff()))
                .map(ExcessRelease.WriteOffLeft::remaining).findFirst().orElse(Money.ZERO);
    }
}
