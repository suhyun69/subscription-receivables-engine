package com.example.subscription.finance.adjustment;

import java.util.List;

import com.example.subscription.billing.application.port.BillingQueries;
import com.example.subscription.billing.application.port.Invoice;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.tla.TlaAction;
import com.example.subscription.common.tla.TlaVariable;
import com.example.subscription.finance.application.ReceivableEvents.Adjustment;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.OperationContext;
import com.example.subscription.receivables.application.port.Movement;
import com.example.subscription.receivables.application.port.MovementKind;
import com.example.subscription.receivables.application.port.NewMovement;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Component;

/**
 * 잘못한 감액의 정정(Q41). 원래 감액을 가리키고 되돌린 만큼을 추가 청구 문서로 다시 청구한다.
 * 감액할 때 풀린 충당과 상각은 저절로 되살리지 않는다.
 */
@Component
class ReverseCreditAction implements AdjustmentAction<ReverseCreditAction.CreditReversal> {

    /** @param credit 되돌릴 감액 거래 */
    record CreditReversal(ReceivableId receivableId, MovementId credit, Money amount) {
    }

    private final ReceivableQueries receivables;
    private final BillingQueries invoices;
    private final AdditionalCharge charges;

    ReverseCreditAction(ReceivableQueries receivables, BillingQueries invoices, AdditionalCharge charges) {
        this.receivables = receivables;
        this.invoices = invoices;
        this.charges = charges;
    }

    @Override
    public ApprovalType type() {
        return ApprovalType.REVERSE_CREDIT;
    }

    @Override
    public Class<CreditReversal> proposalType() {
        return CreditReversal.class;
    }

    @Override
    public void validate(OperationContext context, CreditReversal proposal) {
        context.requireCustomer(receivables.get(proposal.receivableId()).customerId());
        if (!proposal.amount().positive()) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "되돌릴 금액은 0보다 커야 한다");
        }
        effect(proposal);
    }

    /** 채권의 금액이 같아도 이 감액에서 남은 금액은 다를 수 있다. */
    @Override
    public String observedState(CreditReversal proposal) {
        return charges.observedState(proposal.receivableId()) + ",left=" + left(proposal).amount();
    }

    @Override
    public AdjustmentEffect effect(CreditReversal proposal) {
        AdjustmentEffect effect = charges.effect(proposal.receivableId(), proposal.amount());
        requireNotVoided(proposal);
        if (proposal.amount().compareTo(left(proposal)) > 0) {
            throw new BusinessException(ErrorCode.BALANCE_CHANGED, "이 감액에서 남은 금액보다 많이 되돌릴 수 없다");
        }
        return effect;
    }

    @Override
    @TlaAction("R07.ReverseCredit")
    public void execute(OperationContext context, CreditReversal proposal) {
        charges.charge(context, proposal.receivableId(), proposal.amount(), "감액 정정", Adjustment.REVERSE_CREDIT,
                note -> NewMovement.reverseCredit(proposal.amount(), note, proposal.credit()));
    }

    /**
     * 취소는 그때까지의 추가 청구와 차감을 모두 끝낸다(Q22). 그 전의 감액을 되돌리면 취소한 청구의 금액이
     * 대체 청구에 더해지므로 거부한다.
     */
    private void requireNotVoided(CreditReversal proposal) {
        Movement credit = credit(proposal);
        List<Invoice> documents = invoices.invoicesOf(receivables.get(proposal.receivableId()).cycleId());
        boolean voided = documents.stream().dropWhile(document -> !document.id().equals(credit.invoiceId()))
                .anyMatch(document -> document.kind() == Invoice.Kind.VOID_NOTE);
        if (voided) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "감액한 청구가 이미 취소됐다. 더 받을 돈이 있으면 추가로 청구한다");
        }
    }

    @TlaVariable("R07.cr")
    private Money left(CreditReversal proposal) {
        return receivables.movements(proposal.receivableId()).stream()
                .filter(movement -> proposal.credit().equals(movement.reverses()))
                .map(Movement::amount)
                .reduce(credit(proposal).amount().negate(), Money::minus);
    }

    private Movement credit(CreditReversal proposal) {
        return receivables.movements(proposal.receivableId()).stream()
                .filter(movement -> movement.id().equals(proposal.credit()) && movement.kind() == MovementKind.CREDIT)
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "이 채권의 감액 거래를 찾을 수 없다"));
    }
}
