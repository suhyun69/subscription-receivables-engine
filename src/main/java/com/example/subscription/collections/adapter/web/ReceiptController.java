package com.example.subscription.collections.adapter.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.example.subscription.collections.application.ReceiptRegistration;
import com.example.subscription.collections.application.ReceiptRegistration.Details;
import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.ReceiptId;
import com.example.subscription.common.security.CurrentActor;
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

/** 수납 등록과 입금자 확인. 충당은 finance.settlement가 맡는다. */
@RestController
@RequestMapping("/admin/receipts")
class ReceiptController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final ReceiptRegistration registration;
    private final CurrentActor currentActor;

    ReceiptController(ReceiptRegistration registration, CurrentActor currentActor) {
        this.registration = registration;
        this.currentActor = currentActor;
    }

    /**
     * @param customerId        입금자를 모르면 비운다
     * @param source            은행 코드
     * @param replacesReceiptId 취소한 입금을 다시 등록하면 그 취소된 수납(Q45). 처음 등록하면 비운다
     */
    record Registration(UUID customerId, @NotNull NewReceipt.Method method, String source, String sourceAccount,
            String externalTxnId, String payerName, String proofRef, @NotNull Instant receivedAt, @NotNull Long amount,
            String reason, UUID replacesReceiptId) {

        NewReceipt receipt() {
            return new NewReceipt(customerId == null ? null : new CustomerId(customerId), method, source, sourceAccount,
                    externalTxnId, payerName, proofRef, receivedAt, Money.won(amount));
        }
    }

    record Match(@NotNull UUID customerId, String reason) {
    }

    @PostMapping
    Details register(@RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Registration body) {
        var actor = currentActor.get();
        var recorded = body.replacesReceiptId() == null ? registration.register(body.receipt(), body.reason(), key, actor)
                : registration.registerAgain(new ReceiptId(body.replacesReceiptId()), body.receipt(), body.reason(), key, actor);
        return registration.details(recorded.id(), actor);
    }

    @PostMapping("/{id}/match")
    Details match(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @Valid @RequestBody Match body) {
        var actor = currentActor.get();
        return registration.details(registration.identify(new ReceiptId(id), new CustomerId(body.customerId()), body.reason(),
                key, actor), actor);
    }

    @GetMapping("/{id}")
    Details get(@PathVariable UUID id) {
        return registration.details(new ReceiptId(id), currentActor.get());
    }

    /** 고객을 적지 않으면 입금자를 모르는 수납을 돌려준다. */
    @GetMapping
    List<Details> list(@RequestParam(required = false) UUID customerId) {
        var actor = currentActor.get();
        return customerId == null ? registration.findUnidentified(actor)
                : registration.findByCustomer(new CustomerId(customerId), actor);
    }
}
