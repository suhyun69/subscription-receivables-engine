package com.example.subscription.subscription.application;

import java.time.LocalDate;
import java.util.List;

import com.example.subscription.billing.application.port.CyclePlan;
import com.example.subscription.billing.application.port.InvoiceLine;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.subscription.application.port.SubscriptionStatus;

/**
 * 변경의 예상 결과(R01-06).
 *
 * @param cycle   금액이 달라지는 회차. 해지나 일시정지처럼 청구가 멈추면 {@code null}
 * @param amount  그 회차의 예상 청구액. 즉시 업그레이드면 추가 청구액이다. 청구가 멈추면 {@code null}
 * @param dueDate 예상 납부기한. 즉시 업그레이드면 추가 청구의 납부기한이다(Q33)
 */
public record ChangePreview(ChangeType type, ChangeTiming timing, LocalDate effectiveDate, Conditions before,
        Conditions after, CyclePlan cycle, List<InvoiceLine> lines, Money amount, LocalDate dueDate) {

    public record Conditions(SubscriptionStatus status, int anchorDay, PlanVersionId planVersionId) {
    }

    /** 확인한 결과와 비교할 부분. 변경 전 조건과 항목의 설명 문구는 결과가 아니라서 뺀다. */
    ChangePreview comparable() {
        var withoutText = lines.stream()
                .map(line -> new InvoiceLine(line.type(), line.amount(), line.quantityDays(), line.denominatorDays(), null))
                .toList();
        return new ChangePreview(type, timing, effectiveDate, null, after, cycle, withoutText, amount, dueDate);
    }
}
