package com.example.subscription.billing;

import com.example.subscription.payment.adapter.pg.FakePaymentProvider;

/** 구조 테스트가 잡아야 하는 예. 다른 모듈의 어댑터를 바로 쓴다. */
public class BoundaryViolation {

    FakePaymentProvider provider;
}
