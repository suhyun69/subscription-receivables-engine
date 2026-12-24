package com.example.subscription.reconciliation.adapter.web;

import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.reconciliation.application.ExternalRequestSwitch;
import com.example.subscription.reconciliation.application.ExternalRequestSwitch.State;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 결제와 환불 요청의 중지, 복원 뒤 대조 완료 기록, 재개(R08-06). */
@RestController
@RequestMapping("/admin/external-requests")
class ExternalRequestController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final ExternalRequestSwitch requests;
    private final CurrentActor currentActor;

    ExternalRequestController(ExternalRequestSwitch requests, CurrentActor currentActor) {
        this.requests = requests;
        this.currentActor = currentActor;
    }

    record Change(String reason) {
    }

    @GetMapping
    State state() {
        return requests.state(currentActor.get());
    }

    @PostMapping("/finish-recovery-check")
    State finishRecoveryCheck(@RequestHeader(REQUEST_KEY) String key, @RequestBody Change body) {
        return requests.finishRecoveryCheck(body.reason(), key, currentActor.get());
    }

    @PostMapping("/turn-on")
    State turnOn(@RequestHeader(REQUEST_KEY) String key, @RequestBody Change body) {
        return requests.turnOn(body.reason(), key, currentActor.get());
    }

    @PostMapping("/turn-off")
    State turnOff(@RequestHeader(REQUEST_KEY) String key, @RequestBody Change body) {
        return requests.turnOff(body.reason(), key, currentActor.get());
    }
}
