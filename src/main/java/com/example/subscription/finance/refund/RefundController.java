package com.example.subscription.finance.refund;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.subscription.collections.application.port.Receipt;
import com.example.subscription.collections.application.port.ReceiptQueries;
import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.id.RefundId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalType;
import com.example.subscription.finance.application.port.Approvals;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 환불과 수납 취소, 반영하지 못한 차지백 처리의 승인 요청. 승인과 실행은 {@code /admin/approvals}에서 한다. */
@RestController
@RequestMapping("/admin")
class RefundController {

    private final Approvals approvals;
    private final ReceiptQueries receipts;
    private final RefundStore refunds;
    private final ManualRefunds manualRefunds;
    private final CurrentActor currentActor;

    RefundController(Approvals approvals, ReceiptQueries receipts, RefundStore refunds, ManualRefunds manualRefunds,
            CurrentActor currentActor) {
        this.approvals = approvals;
        this.receipts = receipts;
        this.refunds = refunds;
        this.manualRefunds = manualRefunds;
        this.currentActor = currentActor;
    }

    record NewRefund(@NotNull Long amount, String reason) {
    }

    @PostMapping("/receipts/{id}/refunds")
    Approval request(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody NewRefund body) {
        return requestApproval(ApprovalType.REFUND, id,
                new RefundAction.Proposal(new ReceiptId(id), Money.won(body.amount())), body.reason(), key);
    }

    record Reason(String reason) {
    }

    /** 잘못 등록한 입금의 수납 취소를 요청한다(Q44). */
    @PostMapping("/receipts/{id}/reversal")
    Approval requestReversal(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key, @RequestBody Reason body) {
        return requestApproval(ApprovalType.REVERSE_RECEIPT, id, new ReverseReceiptAction.Proposal(new ReceiptId(id)),
                body.reason(), key);
    }

    record HeldReturnResolution(@NotNull HeldReturns.Resolution resolution, String reason) {
    }

    /**
     * 반영하지 못한 차지백이나 강제 취소의 처리를 요청한다(Q49).
     *
     * @param returnTxnId 반환의 외부 거래 번호. 차이 건에 적혀 있다
     */
    @PostMapping("/receipts/{id}/held-returns/{returnTxnId}/resolution")
    Approval requestResolution(@PathVariable UUID id, @PathVariable String returnTxnId,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody HeldReturnResolution body) {
        return requestApproval(ApprovalType.RESOLVE_HELD_RETURN, id,
                new ResolveHeldReturnAction.Proposal(new ReceiptId(id), returnTxnId, body.resolution()), body.reason(), key);
    }

    private Approval requestApproval(ApprovalType type, UUID receiptId, Object proposal, String reason, String key) {
        var actor = currentActor.get();
        // 권한이 없으면 수납이 있는지도 알리지 않는다.
        actor.requireAny(Role.FINANCE_OPERATOR);
        Receipt receipt = receipts.get(new ReceiptId(receiptId));
        if (receipt.customerId() == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "고객을 확인하지 않은 수납은 환불하거나 취소할 수 없다");
        }
        return approvals.request(type, receipt.customerId(), receiptId, proposal, reason, key, actor);
    }

    /**
     * 송금했으면 앞의 셋을, 송금하지 못했으면 {@code failureReason}만 적는다.
     *
     * @param transferTxnId 송금 거래번호
     */
    record ManualResult(String transferTxnId, String proofRef, Instant transferredAt, String failureReason) {
    }

    /** 담당자가 직접 송금한 환불의 결과를 등록한다(Q43). */
    @PostMapping("/refunds/{id}/manual-result")
    Refund registerResult(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key, @RequestBody ManualResult body) {
        var actor = currentActor.get();
        boolean transferred = body.transferTxnId() != null || body.proofRef() != null || body.transferredAt() != null;
        if (transferred && body.failureReason() != null) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "송금 결과와 송금하지 못한 사유를 함께 적을 수 없다");
        }
        return transferred
                ? manualRefunds.transferred(new RefundId(id), body.transferTxnId(), body.proofRef(), body.transferredAt(), key, actor)
                : manualRefunds.failed(new RefundId(id), body.failureReason(), key, actor);
    }

    /** 조건이 없으면 결과를 확인하지 못한 환불이다. */
    @GetMapping("/refunds")
    List<Refund> list(@RequestParam(defaultValue = "UNKNOWN") RefundStatus status) {
        requireReader();
        return refunds.findByStatus(status);
    }

    @GetMapping(path = "/refunds", params = "receiptId")
    List<Refund> ofReceipt(@RequestParam UUID receiptId) {
        requireReader();
        return refunds.findByReceipt(new ReceiptId(receiptId));
    }

    @GetMapping("/refunds/{id}")
    Refund get(@PathVariable UUID id) {
        requireReader();
        return refunds.get(new RefundId(id));
    }

    private void requireReader() {
        currentActor.get().requireAny(Role.FINANCE_OPERATOR, Role.APPROVER, Role.COLLECTION_OPERATOR, Role.SUPPORT_READONLY);
    }
}
