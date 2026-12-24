package com.example.subscription.billing.adapter.web;

import java.time.LocalDate;
import java.util.UUID;

import com.example.subscription.billing.application.CycleService;
import com.example.subscription.billing.application.port.BillingCycle;
import com.example.subscription.common.id.CycleId;
import com.example.subscription.common.id.InvoiceId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.CurrentActor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BillingController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final CycleService cycles;
    private final CurrentActor currentActor;

    BillingController(CycleService cycles, CurrentActor currentActor) {
        this.cycles = cycles;
        this.currentActor = currentActor;
    }

    record MoveCollectionDate(LocalDate collectionDate, long expectedVersion, String reason) {
    }

    @GetMapping("/subscriptions/{id}/cycles")
    CycleService.Overview cycles(@PathVariable UUID id) {
        return cycles.overview(new SubscriptionId(id), currentActor.get());
    }

    @GetMapping("/invoices/{id}")
    CycleService.InvoiceDetail invoice(@PathVariable UUID id) {
        return cycles.invoice(new InvoiceId(id), currentActor.get());
    }

    @PostMapping("/admin/subscriptions/{id}/next-cycle")
    BillingCycle planNext(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key) {
        return cycles.planNext(new SubscriptionId(id), key, currentActor.get());
    }

    @PostMapping("/admin/cycles/{id}/collection-date")
    BillingCycle moveCollectionDate(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key,
            @RequestBody MoveCollectionDate body) {
        return cycles.moveCollectionDate(new CycleId(id), body.collectionDate(), body.expectedVersion(), body.reason(), key,
                currentActor.get());
    }
}
