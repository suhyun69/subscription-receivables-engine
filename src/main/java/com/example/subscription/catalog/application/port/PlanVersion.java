package com.example.subscription.catalog.application.port;

import java.time.LocalDate;

import com.example.subscription.common.Money;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;

/** 발행된 요금제 버전. */
public record PlanVersion(PlanVersionId id, PlanId planId, int versionNo, Money price, Audience audience,
        LocalDate effectiveFrom, boolean onSale) {

    /** 적용 대상(R01-02). */
    public enum Audience { NEW_SUBSCRIBERS, ALL_SUBSCRIBERS }
}
