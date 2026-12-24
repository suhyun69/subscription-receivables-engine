package com.example.subscription.reporting.adapter.web;

import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.reporting.application.BillingSummary;
import com.example.subscription.reporting.application.BillingSummaryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
class BillingSummaryController {

    private final BillingSummaryService summaries;
    private final CurrentActor currentActor;

    BillingSummaryController(BillingSummaryService summaries, CurrentActor currentActor) {
        this.summaries = summaries;
        this.currentActor = currentActor;
    }

    @GetMapping("/me/billing-summary")
    BillingSummary own() {
        return summaries.own(currentActor.get());
    }

    @GetMapping("/admin/customers/{customerId}/billing-summary")
    BillingSummary of(@PathVariable UUID customerId) {
        return summaries.of(new CustomerId(customerId), currentActor.get());
    }
}
