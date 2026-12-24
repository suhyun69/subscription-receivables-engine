package com.example.subscription.subscription.adapter.web;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.ChangeId;
import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.PolicyVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.subscription.application.ChangeRequest;
import com.example.subscription.subscription.application.ChangeService;
import com.example.subscription.subscription.application.ChangeService.ConfirmedChange;
import com.example.subscription.subscription.application.ChangeTiming;
import com.example.subscription.subscription.application.ChangeType;
import com.example.subscription.subscription.application.ConfirmablePreview;
import com.example.subscription.subscription.application.ScheduledChange;
import com.example.subscription.subscription.application.SubscriptionService;
import com.example.subscription.subscription.application.SubscriptionService.NewSubscription;
import com.example.subscription.subscription.application.port.Subscription;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 즉시 업그레이드는 추가 청구와 한 거래라서 finance의 API가 받는다. 미리보기는 여기서 한다. */
@RestController
class SubscriptionController {

    private static final String REQUEST_KEY = "Idempotency-Key";
    private static final int PAGE_SIZE = 100;

    private final SubscriptionService subscriptions;
    private final ChangeService changes;
    private final CurrentActor currentActor;

    SubscriptionController(SubscriptionService subscriptions, ChangeService changes, CurrentActor currentActor) {
        this.subscriptions = subscriptions;
        this.changes = changes;
        this.currentActor = currentActor;
    }

    record Reason(String reason) {
    }

    record ReconfirmBody(String previewDigest, String reason, String consentRef) {
    }

    record StartBody(UUID customerId, UUID planVersionId, UUID billingPolicyId, UUID discountPolicyId, UUID dunningPolicyId,
            String reason) {
    }

    record ChangeBody(ChangeType type, ChangeTiming timing, UUID planVersionId, Integer anchorDay, String previewDigest,
            String reason, String consentRef) {

        ChangeRequest request() {
            return new ChangeRequest(type, timing, planVersionId == null ? null : new PlanVersionId(planVersionId), anchorDay);
        }
    }

    @PostMapping("/subscriptions")
    Subscription start(@RequestHeader(REQUEST_KEY) String key, @RequestBody StartBody body) {
        var request = new NewSubscription(body.customerId() == null ? null : new CustomerId(body.customerId()),
                body.planVersionId() == null ? null : new PlanVersionId(body.planVersionId()), policy(body.billingPolicyId()),
                policy(body.discountPolicyId()), policy(body.dunningPolicyId()));
        return subscriptions.start(request, body.reason(), key, currentActor.get());
    }

    @GetMapping("/subscriptions/{id}")
    SubscriptionService.Details get(@PathVariable UUID id) {
        return subscriptions.details(new SubscriptionId(id), currentActor.get());
    }

    @GetMapping("/subscriptions/{id}/changes")
    List<ScheduledChange> changes(@PathVariable UUID id) {
        return changes.changesOf(new SubscriptionId(id), currentActor.get());
    }

    @PostMapping("/subscriptions/{id}/changes/preview")
    ConfirmablePreview preview(@PathVariable UUID id, @RequestBody ChangeBody body) {
        return changes.preview(new SubscriptionId(id), body.request(), currentActor.get());
    }

    @PostMapping("/subscriptions/{id}/changes")
    ScheduledChange change(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody ChangeBody body) {
        var change = new ConfirmedChange(body.request(), body.previewDigest(), body.reason(), body.consentRef());
        return body.type() == ChangeType.RESUME
                ? changes.resume(new SubscriptionId(id), change, key, currentActor.get())
                : changes.schedule(new SubscriptionId(id), change, key, currentActor.get());
    }

    @PostMapping("/subscriptions/{id}/changes/{changeId}/cancel")
    ScheduledChange withdraw(@PathVariable UUID id, @PathVariable UUID changeId, @RequestHeader(REQUEST_KEY) String key,
            @RequestBody Reason body) {
        return changes.withdraw(new SubscriptionId(id), new ChangeId(changeId), body.reason(), key, currentActor.get());
    }

    /** 보류된 변경을 지금 적용하면 어떻게 되는가. 고객에게 다시 확인받을 내용이다(Q36). */
    @GetMapping("/subscriptions/{id}/changes/{changeId}/preview")
    ConfirmablePreview previewHeld(@PathVariable UUID id, @PathVariable UUID changeId) {
        return changes.previewHeld(new SubscriptionId(id), new ChangeId(changeId), currentActor.get());
    }

    @PostMapping("/subscriptions/{id}/changes/{changeId}/reconfirm")
    ScheduledChange reconfirm(@PathVariable UUID id, @PathVariable UUID changeId, @RequestHeader(REQUEST_KEY) String key,
            @RequestBody ReconfirmBody body) {
        return changes.reconfirm(new SubscriptionId(id), new ChangeId(changeId), body.previewDigest(), body.reason(),
                body.consentRef(), key, currentActor.get());
    }

    /** 담당자를 기다리는 변경(Q32). 다시 확인받아 적용하거나 취소하면 밀린 회차가 다시 확정된다. */
    @GetMapping("/admin/held-changes")
    List<ScheduledChange> held() {
        return changes.held(PAGE_SIZE, currentActor.get());
    }

    @PostMapping("/admin/subscriptions/{id}/suspend")
    Subscription suspend(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return subscriptions.suspend(new SubscriptionId(id), body.reason(), key, currentActor.get());
    }

    @PostMapping("/admin/subscriptions/{id}/restore")
    Subscription restore(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return subscriptions.restore(new SubscriptionId(id), body.reason(), key, currentActor.get());
    }

    private static PolicyVersionId policy(UUID id) {
        return id == null ? null : new PolicyVersionId(id);
    }
}
