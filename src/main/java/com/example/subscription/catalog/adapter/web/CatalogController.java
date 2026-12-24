package com.example.subscription.catalog.adapter.web;

import java.time.LocalDate;
import java.util.UUID;

import com.example.subscription.catalog.application.CatalogService;
import com.example.subscription.catalog.application.CatalogService.NewPlan;
import com.example.subscription.catalog.application.CatalogService.NewPlanVersion;
import com.example.subscription.catalog.application.CatalogService.NewPolicyVersion;
import com.example.subscription.catalog.application.SalesStatus;
import com.example.subscription.catalog.application.port.PlanVersion.Audience;
import com.example.subscription.common.Money;
import com.example.subscription.common.id.PlanId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.security.CurrentActor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin")
class CatalogController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final CatalogService catalog;
    private final CurrentActor currentActor;

    CatalogController(CatalogService catalog, CurrentActor currentActor) {
        this.catalog = catalog;
        this.currentActor = currentActor;
    }

    record Reason(String reason) {
    }

    record PlanVersionBody(long price, Audience audience, LocalDate effectiveFrom) {
    }

    @PostMapping("/plans")
    PlanId createPlan(@RequestHeader(REQUEST_KEY) String key, @RequestBody NewPlan body) {
        return catalog.createPlan(body, key, currentActor.get());
    }

    @PostMapping("/plans/{id}/versions")
    PlanVersionId draftPlanVersion(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key,
            @RequestBody PlanVersionBody body) {
        var version = new NewPlanVersion(Money.won(body.price()), body.audience(), body.effectiveFrom());
        return catalog.draftPlanVersion(new PlanId(id), version, key, currentActor.get());
    }

    @PostMapping("/plan-versions/{id}/publish")
    PlanVersionId publishPlanVersion(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return catalog.publishPlanVersion(new PlanVersionId(id), body.reason(), key, currentActor.get());
    }

    @PostMapping("/plans/{id}/start-sale")
    SalesStatus startSale(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return catalog.startSale(new PlanId(id), body.reason(), key, currentActor.get());
    }

    @PostMapping("/plans/{id}/stop-sale")
    SalesStatus stopSale(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return catalog.stopSale(new PlanId(id), body.reason(), key, currentActor.get());
    }

    @PostMapping("/policy-versions")
    PolicyVersionId draftPolicyVersion(@RequestHeader(REQUEST_KEY) String key, @RequestBody NewPolicyVersion body) {
        return catalog.draftPolicyVersion(body, key, currentActor.get());
    }

    @PostMapping("/policy-versions/{id}/publish")
    PolicyVersionId publishPolicyVersion(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return catalog.publishPolicyVersion(new PolicyVersionId(id), body.reason(), key, currentActor.get());
    }
}
