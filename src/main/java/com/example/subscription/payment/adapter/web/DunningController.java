package com.example.subscription.payment.adapter.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.payment.application.CollectionOperationService;
import com.example.subscription.payment.application.CollectionOperationService.CollectionView;
import com.example.subscription.payment.application.CollectionOperationService.ConfirmedResult;
import com.example.subscription.payment.application.LostPaymentService;
import com.example.subscription.payment.application.LostPaymentService.RegisteredPayment;
import com.example.subscription.payment.domain.CollectionStatus;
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

/** 담당자의 자동 회수 화면(R04-03). */
@RestController
@RequestMapping("/admin")
class DunningController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final CollectionOperationService collections;
    private final LostPaymentService lostPayments;
    private final CurrentActor currentActor;

    DunningController(CollectionOperationService collections, LostPaymentService lostPayments, CurrentActor currentActor) {
        this.collections = collections;
        this.lostPayments = lostPayments;
        this.currentActor = currentActor;
    }

    record Reason(String reason) {
    }

    /**
     * @param paymentRequestKey 결제사에 있는 결제 요청 번호. {@code 채권번호-순번}
     * @param proofRef          채권까지 사라져 새 채권에 등록할 때의 증빙(Q56). 같은 채권이면 없어도 된다
     */
    record LostPayment(String paymentRequestKey, String proofRef, String reason) {
    }

    /** @param charged 출금됐는가. 아니면 거래 번호와 시각은 비운다 */
    record Confirm(@NotNull Boolean charged, String txnId, Instant occurredAt, String proofRef, String reason) {
    }

    @GetMapping("/dunning-cases")
    List<CollectionView> search(@RequestParam(required = false) CollectionStatus status,
            @RequestParam(required = false) UUID customerId, @RequestParam(required = false) UUID after) {
        return collections.search(status, customerId == null ? null : new CustomerId(customerId),
                after == null ? null : new ReceivableId(after), currentActor.get());
    }

    @GetMapping("/dunning-cases/{receivableId}")
    CollectionView find(@PathVariable UUID receivableId) {
        return collections.find(new ReceivableId(receivableId), currentActor.get());
    }

    @PostMapping("/dunning-cases/{receivableId}/stop")
    CollectionView stop(@PathVariable UUID receivableId, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return collections.stop(new ReceivableId(receivableId), body.reason(), key, currentActor.get());
    }

    /** 복원으로 사라진 카드 결제를 결제사에서 확인해 수납으로 등록한다(Q48). */
    @PostMapping("/dunning-cases/{receivableId}/lost-payments")
    RegisteredPayment registerLost(@PathVariable UUID receivableId, @RequestHeader(REQUEST_KEY) String key,
            @RequestBody LostPayment body) {
        return lostPayments.register(new ReceivableId(receivableId), body.paymentRequestKey(), body.proofRef(), body.reason(), key,
                currentActor.get());
    }

    @PostMapping("/payments/{id}/confirm")
    CollectionView confirm(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Confirm body) {
        return collections.confirm(new AttemptId(id),
                new ConfirmedResult(body.charged(), body.txnId(), body.occurredAt(), body.proofRef()), body.reason(), key,
                currentActor.get());
    }
}
