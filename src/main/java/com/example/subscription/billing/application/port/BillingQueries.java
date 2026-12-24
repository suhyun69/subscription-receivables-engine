package com.example.subscription.billing.application.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;

/** 회차와 청구 문서의 조회. */
public interface BillingQueries {

    BillingCycle cycle(CycleId id);

    /** 그 날짜를 포함하는 확정된 회차. */
    Optional<BillingCycle> finalizedCycleOn(SubscriptionId subscriptionId, LocalDate date);

    List<BillingCycle> cyclesOf(SubscriptionId subscriptionId);

    /** 이 구독에서 할인을 센 확정 회차의 수. 0원 회차는 세고 재발행은 세지 않는다(Q17). */
    int countDiscountedCycles(SubscriptionId subscriptionId, PolicyVersionId discountPolicyId);

    Invoice invoice(InvoiceId id);

    /** 회차의 모든 문서. 만든 순서다. */
    List<Invoice> invoicesOf(CycleId cycleId);

    /** 회차에서 아직 취소되지 않은 원본이나 대체 청구. */
    Optional<Invoice> effectiveInvoice(CycleId cycleId);
}
