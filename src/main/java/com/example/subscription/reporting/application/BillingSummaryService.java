package com.example.subscription.reporting.application;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.example.subscription.common.BusinessTime;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.Actor;
import com.example.subscription.common.security.Role;
import com.example.subscription.reporting.application.BillingSummary.Cycle;
import com.example.subscription.reporting.application.BillingSummary.Receipt;
import com.example.subscription.reporting.application.BillingSummary.Totals;
import com.example.subscription.subscription.application.port.Subscription;
import com.example.subscription.subscription.application.port.SubscriptionQueries;
import com.example.subscription.subscription.application.port.SubscriptionStatus;
import org.springframework.stereotype.Service;

/** 고객별 청구 요약(R06-01, R06-02). 현재만 보인다. 과거의 금액은 {@link ReceivableReportService}로 조회한다. */
@Service
public class BillingSummaryService {

    private final BillingSummaryStore store;
    private final BillingForecast forecast;
    private final SubscriptionQueries subscriptions;
    private final SnapshotReader reader;
    private final BusinessTime time;

    BillingSummaryService(BillingSummaryStore store, BillingForecast forecast, SubscriptionQueries subscriptions,
            SnapshotReader reader, BusinessTime time) {
        this.store = store;
        this.forecast = forecast;
        this.subscriptions = subscriptions;
        this.reader = reader;
        this.time = time;
    }

    /** 로그인한 고객 자신의 요약. 고객 번호는 요청에서 받지 않는다. */
    public BillingSummary own(Actor actor) {
        actor.requireAny(Role.CUSTOMER);
        return read(actor.customerId()).forCustomer();
    }

    /** 운영자가 보는 고객 한 명의 요약. 고객 원장이 외부에 있어 모르는 번호면 빈 요약이다. */
    public BillingSummary of(CustomerId customerId, Actor actor) {
        actor.requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR, Role.APPROVER, Role.SUPPORT_READONLY);
        return read(customerId);
    }

    private BillingSummary read(CustomerId customerId) {
        LocalDate today = time.today();
        return reader.readCurrent(() -> {
            Map<UUID, List<Cycle>> finalized = store.finalizedCycles(customerId, today);
            List<Receipt> receipts = store.receipts(customerId);
            var shown = subscriptions.findByCustomer(customerId).stream()
                    .map(subscription -> subscription(subscription, finalized, today)).toList();
            return new BillingSummary(customerId.value(), today, totals(finalized, receipts),
                    store.activePaymentMethod(customerId).orElse(null), shown, receipts);
        });
    }

    private BillingSummary.Subscription subscription(Subscription subscription, Map<UUID, List<Cycle>> finalized, LocalDate today) {
        var cycles = new ArrayList<>(finalized.getOrDefault(subscription.id().value(), List.of()));
        if (subscription.status() == SubscriptionStatus.ACTIVE) {
            cycles.add(forecast.next(subscription));
        }
        var plan = store.plan(subscription.id(), today);
        return new BillingSummary.Subscription(subscription.id().value(), subscription.status(), plan.name(), plan.price(),
                subscription.joinedOn(), cycles);
    }

    private static Totals totals(Map<UUID, List<Cycle>> finalized, List<Receipt> receipts) {
        var receivables = finalized.values().stream().flatMap(List::stream).map(Cycle::receivable).toList();
        return new Totals(receivables.stream().mapToLong(BillingSummary.Receivable::confirmed).sum(),
                receivables.stream().mapToLong(BillingSummary.Receivable::collected).sum(),
                receivables.stream().mapToLong(BillingSummary.Receivable::writtenOff).sum(),
                receivables.stream().mapToLong(BillingSummary.Receivable::outstanding).sum(),
                receivables.stream().filter(BillingSummary.Receivable::overdue)
                        .mapToLong(BillingSummary.Receivable::outstanding).sum(),
                receipts.stream().mapToLong(Receipt::unallocated).sum());
    }
}
