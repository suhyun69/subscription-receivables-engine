package com.example.subscription.payment.adapter.web;

import java.util.UUID;

import com.example.subscription.common.BusinessException;
import com.example.subscription.common.ErrorCode;
import com.example.subscription.common.id.AttemptId;
import com.example.subscription.common.id.ReceivableId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.payment.application.CustomerPaymentService;
import com.example.subscription.payment.application.CustomerPaymentService.PaymentView;
import com.example.subscription.payment.application.PaymentMethodService;
import com.example.subscription.payment.domain.PaymentMethod;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 고객의 결제수단과 직접 납부. */
@RestController
class PaymentController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final CustomerPaymentService payments;
    private final PaymentMethodService methods;
    private final CurrentActor currentActor;

    PaymentController(CustomerPaymentService payments, PaymentMethodService methods, CurrentActor currentActor) {
        this.payments = payments;
        this.methods = methods;
        this.currentActor = currentActor;
    }

    record NewMethod(String provider, String token, String maskedDisplay) {

        /** 로그에 토큰이 남지 않게 한다. */
        @Override
        public String toString() {
            return "NewMethod[" + provider + "]";
        }
    }

    @PostMapping("/receivables/{id}/payments")
    PaymentView pay(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key) {
        return payments.pay(new ReceivableId(id), key, currentActor.get());
    }

    @GetMapping("/payments/{id}")
    PaymentView payment(@PathVariable UUID id) {
        return payments.find(new AttemptId(id), currentActor.get());
    }

    @PostMapping("/payment-methods")
    PaymentMethod change(@RequestHeader(REQUEST_KEY) String key, @RequestBody NewMethod body) {
        return methods.change(body.provider(), body.token(), body.maskedDisplay(), key, currentActor.get());
    }

    @GetMapping("/payment-methods/current")
    PaymentMethod current() {
        return methods.current(currentActor.get())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "등록한 결제수단이 없다"));
    }
}
