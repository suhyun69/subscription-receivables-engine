package com.example.subscription.catalog.application;

import com.example.subscription.catalog.application.port.BillingPolicy;
import com.example.subscription.catalog.application.port.DiscountPolicy;
import com.example.subscription.catalog.application.port.DunningPolicy;

/** 정책의 종류와 그 종류에서 고를 수 있는 값(Q31). */
public enum PolicyFamily {

    BILLING(BillingPolicy.class),
    DISCOUNT(DiscountPolicy.class),
    DUNNING(DunningPolicy.class);

    private final Class<?> configType;

    PolicyFamily(Class<?> configType) {
        this.configType = configType;
    }

    Class<?> configType() {
        return configType;
    }
}
