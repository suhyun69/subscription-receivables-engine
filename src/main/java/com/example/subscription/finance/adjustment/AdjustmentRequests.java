package com.example.subscription.finance.adjustment;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.adjustment.AddChargeAction.Charge;
import com.example.subscription.finance.adjustment.CreditAction.Credit;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.InvoiceCorrection;
import com.example.subscription.finance.adjustment.ReverseCreditAction.CreditReversal;
import com.example.subscription.finance.adjustment.ReverseWriteOffAction.WriteOffReversal;
import com.example.subscription.finance.adjustment.WriteOffAction.WriteOff;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.Approvals;
import com.example.subscription.receivables.application.port.ReceivableQueries;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 조정과 상각의 승인 요청. 금액은 승인된 요청을 실행할 때만 바뀐다. */
@Service
class AdjustmentRequests {

    private final Approvals approvals;
    private final ReceivableQueries receivables;
    private final InvoiceCorrectionAction corrections;
    private final JsonMapper json;
    private final Map<ApprovalType, AdjustmentAction<?>> actions = new EnumMap<>(ApprovalType.class);

    AdjustmentRequests(Approvals approvals, ReceivableQueries receivables, InvoiceCorrectionAction corrections,
            JsonMapper json, List<AdjustmentAction<?>> actions) {
        this.approvals = approvals;
        this.receivables = receivables;
        this.corrections = corrections;
        this.json = json;
        actions.forEach(action -> this.actions.put(action.type(), action));
    }

    Approval credit(ReceivableId id, Money amount, String reason, String requestKey, Actor actor) {
        return request(ApprovalType.CREDIT, id, new Credit(id, amount), reason, requestKey, actor);
    }

    Approval reverseCredit(ReceivableId id, MovementId credit, Money amount, String reason, String requestKey, Actor actor) {
        return request(ApprovalType.REVERSE_CREDIT, id, new CreditReversal(id, credit, amount), reason, requestKey, actor);
    }

    Approval addCharge(ReceivableId id, Money amount, String reason, String requestKey, Actor actor) {
        return request(ApprovalType.ADD_CHARGE, id, new Charge(id, amount), reason, requestKey, actor);
    }

    Approval writeOff(ReceivableId id, Money amount, String reason, String requestKey, Actor actor) {
        return request(ApprovalType.WRITE_OFF, id, new WriteOff(id, amount), reason, requestKey, actor);
    }

    Approval reverseWriteOff(ReceivableId id, MovementId writeOff, Money amount, String reason, String requestKey, Actor actor) {
        return request(ApprovalType.REVERSE_WRITE_OFF, id, new WriteOffReversal(id, writeOff, amount), reason, requestKey, actor);
    }

    Approval correctInvoice(InvoiceCorrection correction, String reason, String requestKey, Actor actor) {
        requireOperator(actor);
        return approvals.request(ApprovalType.VOID_INVOICE, corrections.receivableOf(correction.invoiceId()).customerId(),
                correction.invoiceId().value(), correction, reason, requestKey, actor);
    }

    /** 승인 요청을 지금 실행하면 바뀌는 금액. 이미 끝난 요청에는 없다. */
    AdjustmentEffect effect(ApprovalId id, Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR, Role.APPROVER);
        Approval approval = approvals.get(id);
        AdjustmentAction<?> action = actions.get(approval.type());
        if (action == null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "조정이나 상각의 승인이 아니다: " + approval.type());
        }
        if (approval.status() != ApprovalStatus.PENDING && approval.status() != ApprovalStatus.APPROVED) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "이미 끝난 승인이다: " + approval.status());
        }
        return effect(action, approval.proposal());
    }

    private <P> AdjustmentEffect effect(AdjustmentAction<P> action, JsonNode proposal) {
        return action.effect(json.treeToValue(proposal, action.proposalType()));
    }

    private Approval request(ApprovalType type, ReceivableId id, Object proposal, String reason, String requestKey, Actor actor) {
        requireOperator(actor);
        return approvals.request(type, receivables.get(id).customerId(), id.value(), proposal, reason, requestKey, actor);
    }

    /** 권한이 없으면 채권이 있는지도 알리지 않는다. */
    private static void requireOperator(Actor actor) {
        actor.requireAny(Role.FINANCE_OPERATOR);
    }
}
