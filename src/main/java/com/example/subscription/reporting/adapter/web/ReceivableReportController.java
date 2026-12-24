package com.example.subscription.reporting.adapter.web;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import com.example.subscription.collections.application.port.NewReceipt;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.receivables.application.port.CollectionState;
import com.example.subscription.reporting.application.ReceivableFilter;
import com.example.subscription.reporting.application.ReceivableReport;
import com.example.subscription.reporting.application.ReceivableReportService;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 채권 목록과 합계. {@code asOfDate}는 귀속일의 끝, {@code knownAt}은 저장 시각의 끝이고 둘 다 없으면 현재 잔액이다.
 * 채권 하나의 거래 내역은 receivables가 맡는다.
 */
@RestController
class ReceivableReportController {

    private final ReceivableReportService reports;
    private final CurrentActor currentActor;

    ReceivableReportController(ReceivableReportService reports, CurrentActor currentActor) {
        this.reports = reports;
        this.currentActor = currentActor;
    }

    /** 조건의 뜻은 {@link ReceivableFilter}와 같다. */
    record Conditions(UUID customerId, UUID subscriptionId, SubscriptionStatus subscriptionStatus, Integer cycleNumber,
            LocalDate serviceFrom, LocalDate serviceTo, LocalDate dueFrom, LocalDate dueTo, CollectionState state,
            Boolean overdue, NewReceipt.Method paidBy, Boolean hasPaymentMethod, Boolean disputed) {

        ReceivableFilter filter() {
            return new ReceivableFilter(customer(customerId), subscriptionId == null ? null : new SubscriptionId(subscriptionId),
                    subscriptionStatus, cycleNumber, serviceFrom, serviceTo, dueFrom, dueTo, state, overdue, paidBy,
                    hasPaymentMethod, disputed);
        }
    }

    @GetMapping("/admin/receivables")
    ReceivableReport.Page list(Conditions conditions, @RequestParam(required = false) LocalDate asOfDate,
            @RequestParam(required = false) Instant knownAt, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return reports.list(conditions.filter(), asOfDate, knownAt, cursor, limit, currentActor.get());
    }

    /** 발생 채권, 회수액, 미수잔액, 연체액, 상각액, 미충당 수납금의 합(R10-02). */
    @GetMapping("/admin/reports/summary")
    ReceivableReport.Summary summary(@RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) LocalDate asOfDate, @RequestParam(required = false) Instant knownAt) {
        return reports.summary(customer(customerId), asOfDate, knownAt, currentActor.get());
    }

    private static CustomerId customer(UUID id) {
        return id == null ? null : new CustomerId(id);
    }
}
