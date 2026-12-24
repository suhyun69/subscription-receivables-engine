package com.example.subscription.finance.refund;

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

/** 환불의 승인 요청과 진행 상태. 승인과 실행은 {@code /admin/approvals}에서 한다. */
@RestController
@RequestMapping("/admin")
class RefundController {

    private final Approvals approvals;
    private final ReceiptQueries receipts;
    private final RefundStore refunds;
    private final CurrentActor currentActor;

    RefundController(Approvals approvals, ReceiptQueries receipts, RefundStore refunds, CurrentActor currentActor) {
        this.approvals = approvals;
        this.receipts = receipts;
        this.refunds = refunds;
        this.currentActor = currentActor;
    }

    record NewRefund(@NotNull Long amount, String reason) {
    }

    @PostMapping("/receipts/{id}/refunds")
    Approval request(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody NewRefund body) {
        var actor = currentActor.get();
        // 권한이 없으면 수납이 있는지도 알리지 않는다.
        actor.requireAny(Role.FINANCE_OPERATOR);
        Receipt receipt = receipts.get(new ReceiptId(id));
        if (receipt.customerId() == null) {
            throw new BusinessException(ErrorCode.INVALID_STATE, "고객을 확인하지 않은 수납은 환불할 수 없다");
        }
        return approvals.request(ApprovalType.REFUND, receipt.customerId(), id,
                new RefundAction.Proposal(receipt.id(), Money.won(body.amount())), body.reason(), key, actor);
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
