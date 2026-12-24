package com.example.subscription.finance.adjustment;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.ReceivableEvents;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.payment.application.port.CollectionSchedule;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.Receivable;
import com.example.subscription.receivables.application.port.ReceivableLedger;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/** 상각. 일부만 상각해도 그 채권의 자동 회수를 중단한다(Q23, R04-07). 미납 정지는 풀지 않는다(Q38). */
@Component
class WriteOffAction implements AdjustmentAction<WriteOffAction.WriteOff> {

    record WriteOff(ReceivableId receivableId, Money amount) {
    }

    private final ReceivableQueries receivables;
    private final ReceivableLedger ledger;
    private final CollectionSchedule collection;

    WriteOffAction(ReceivableQueries receivables, ReceivableLedger ledger, CollectionSchedule collection) {
        this.receivables = receivables;
        this.ledger = ledger;
        this.collection = collection;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.WRITE_OFF;
    }

    @Override
    public Class<WriteOff> proposalType() {
        return WriteOff.class;
    }

    @Override
    public void validate(OperationContext context, WriteOff proposal) {
        context.requireCustomer(receivables.get(proposal.receivableId()).customerId());
        if (!proposal.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "상각할 금액은 0보다 커야 한다");
        }
        effect(proposal);
    }

    @Override
    public String observedState(WriteOff proposal) {
        return receivables.get(proposal.receivableId()).observedState();
    }

    @Override
    public AdjustmentEffect effect(WriteOff proposal) {
        Receivable receivable = receivables.get(proposal.receivableId());
        if (proposal.amount().compareTo(receivable.balance()) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "미수잔액보다 많이 상각할 수 없다");
        }
        return AdjustmentEffect.changeWriteOff(receivable, receivable.writtenOff().plus(proposal.amount()));
    }

    @Override
    @TlaAction("R07.RunWriteOff")
    public void execute(OperationContext context, WriteOff proposal) {
        ReceivableId id = proposal.receivableId();
        Receivable before = receivables.get(id);
        ledger.post(context, id, NewMovement.writeOff(proposal.amount()));
        collection.stop(context, id, context.reason());
        ReceivableEvents.adjusted(context, Adjustment.WRITE_OFF, before, receivables.get(id));
    }
}
