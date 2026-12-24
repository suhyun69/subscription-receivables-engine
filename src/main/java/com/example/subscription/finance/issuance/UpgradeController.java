package com.example.subscription.finance.issuance;

import java.util.UUID;

import com.example.subscription.common.id.PlanVersionId;
import com.example.subscription.common.id.SubscriptionId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.finance.issuance.ImmediateUpgrade.UpgradeCharge;
import com.example.subscription.finance.issuance.ImmediateUpgrade.UpgradeRequest;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 즉시 업그레이드. 예상 결과는 구독의 변경 미리보기(PLAN, IMMEDIATE)로 먼저 확인한다. */
@RestController
class UpgradeController {

    private final ImmediateUpgrade upgrades;
    private final CurrentActor currentActor;

    UpgradeController(ImmediateUpgrade upgrades, CurrentActor currentActor) {
        this.upgrades = upgrades;
        this.currentActor = currentActor;
    }

    record UpgradeBody(UUID planVersionId, String previewDigest, String reason, String consentRef) {
    }

    @PostMapping("/subscriptions/{id}/upgrades")
    UpgradeCharge upgrade(@PathVariable UUID id, @RequestHeader("Idempotency-Key") String key, @RequestBody UpgradeBody body) {
        var plan = body.planVersionId() == null ? null : new PlanVersionId(body.planVersionId());
        return upgrades.upgrade(new SubscriptionId(id), new UpgradeRequest(plan, body.previewDigest(), body.consentRef()),
                body.reason(), key, currentActor.get());
    }
}
