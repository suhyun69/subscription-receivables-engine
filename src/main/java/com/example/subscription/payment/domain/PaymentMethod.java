package com.example.subscription.payment.domain;

import java.time.Instant;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PaymentMethodId;

/** 결제수단. 결제사 토큰은 보낼 때만 따로 읽고 여기에 넣지 않는다. */
public record PaymentMethod(PaymentMethodId id, CustomerId customerId, String provider, String maskedDisplay,
        Instant createdAt) {
}
