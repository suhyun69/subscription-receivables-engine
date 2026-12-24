package com.example.subscription.finance.adjustment;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.MovementId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.InvoiceCorrection;
import com.example.subscription.finance.adjustment.InvoiceCorrectionAction.Replacement;
import com.example.subscription.finance.application.port.Approval;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 조정과 상각의 승인 요청. 승인과 실행은 {@code /admin/approvals}에서 한다. */
@RestController
@RequestMapping("/admin")
class AdjustmentController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final AdjustmentRequests requests;
    private final CurrentActor currentActor;

    AdjustmentController(AdjustmentRequests requests, CurrentActor currentActor) {
        this.requests = requests;
        this.currentActor = currentActor;
    }

    record Amount(@NotNull Long amount, String reason) {
    }

    record Line(@NotNull InvoiceLine.Type type, @NotNull Long amount, Integer quantityDays, Integer denominatorDays,
            String description) {
    }

    /** @param reallocate 취소하면서 풀린 돈을 대체 청구에 충당하는가. 비우면 미충당으로 둔다 */
    record NewInvoice(@NotEmpty List<@NotNull @Valid Line> lines, @NotNull LocalDate dueDate, Boolean reallocate) {

        Replacement replacement() {
            return new Replacement(lines.stream().map(line -> new InvoiceLine(line.type(), Money.won(line.amount()),
                    line.quantityDays(), line.denominatorDays(), line.description())).toList(),
                    dueDate, Boolean.TRUE.equals(reallocate));
        }
    }

    /** @param replacement 재발행하지 않으면 비운다 */
    record VoidInvoice(@Valid NewInvoice replacement, String reason) {
    }

    record Reissue(@NotNull @Valid NewInvoice replacement, String reason) {
    }

    /** 감액. */
    @PostMapping("/receivables/{id}/adjustments")
    Approval credit(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Amount body) {
        return requests.credit(new ReceivableId(id), Money.won(body.amount()), body.reason(), key, currentActor.get());
    }

    /**
     * 잘못한 감액의 정정(Q41).
     *
     * @param creditId 원장에 있는 감액 거래의 번호
     */
    @PostMapping("/receivables/{id}/adjustments/{creditId}/reversals")
    Approval reverseCredit(@PathVariable UUID id, @PathVariable UUID creditId, @RequestHeader(REQUEST_KEY) String key,
            @Valid @RequestBody Amount body) {
        return requests.reverseCredit(new ReceivableId(id), new MovementId(creditId), Money.won(body.amount()),
                body.reason(), key, currentActor.get());
    }

    /** 운영자의 추가 청구(Q41). */
    @PostMapping("/receivables/{id}/charges")
    Approval addCharge(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Amount body) {
        return requests.addCharge(new ReceivableId(id), Money.won(body.amount()), body.reason(), key, currentActor.get());
    }

    @PostMapping("/receivables/{id}/writeoffs")
    Approval writeOff(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Amount body) {
        return requests.writeOff(new ReceivableId(id), Money.won(body.amount()), body.reason(), key, currentActor.get());
    }

    /** @param writeOffId 원장에 있는 상각 거래의 번호 */
    @PostMapping("/receivables/{id}/writeoffs/{writeOffId}/reversals")
    Approval reverseWriteOff(@PathVariable UUID id, @PathVariable UUID writeOffId, @RequestHeader(REQUEST_KEY) String key,
            @Valid @RequestBody Amount body) {
        return requests.reverseWriteOff(new ReceivableId(id), new MovementId(writeOffId), Money.won(body.amount()),
                body.reason(), key, currentActor.get());
    }

    /** 청구를 취소한다. 대체 청구를 적으면 같은 거래에서 재발행한다. */
    @PostMapping("/invoices/{id}/void")
    Approval voidInvoice(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody VoidInvoice body) {
        Replacement replacement = body.replacement() == null ? null : body.replacement().replacement();
        return requests.correctInvoice(new InvoiceCorrection(new InvoiceId(id), true, replacement), body.reason(), key,
                currentActor.get());
    }

    /** 이미 취소한 청구를 재발행한다. */
    @PostMapping("/invoices/{id}/reissue")
    Approval reissue(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Reissue body) {
        return requests.correctInvoice(new InvoiceCorrection(new InvoiceId(id), false, body.replacement().replacement()),
                body.reason(), key, currentActor.get());
    }

    /** 승인하기 전에 확인하는 예상 결과. 되돌리는 상각, 푸는 충당, 전후 금액, 납부기한이다. */
    @GetMapping("/approvals/{id}/effect")
    AdjustmentEffect effect(@PathVariable UUID id) {
        return requests.effect(new ApprovalId(id), currentActor.get());
    }
}
