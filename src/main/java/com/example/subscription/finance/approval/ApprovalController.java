package com.example.subscription.finance.approval;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.ApprovalId;
import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.common.security.Role;
import com.example.subscription.finance.application.port.Approval;
import com.example.subscription.finance.application.port.ApprovalStatus;
import com.example.subscription.finance.application.port.Approvals;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 승인 요청은 각 거래의 API가 만든다. 여기서는 조회, 결정, 실행만 한다. */
@RestController
@RequestMapping("/admin/approvals")
class ApprovalController {

    private static final String REQUEST_KEY = "Idempotency-Key";
    private static final int PAGE_SIZE = 100;

    private final Approvals approvals;
    private final CurrentActor currentActor;

    ApprovalController(Approvals approvals, CurrentActor currentActor) {
        this.approvals = approvals;
        this.currentActor = currentActor;
    }

    record Reason(String reason) {
    }

    @GetMapping
    List<Approval> list(@RequestParam(defaultValue = "PENDING") ApprovalStatus status) {
        currentActor.get().requireAny(Role.FINANCE_OPERATOR, Role.APPROVER);
        return approvals.findByStatus(status, PAGE_SIZE);
    }

    @GetMapping("/{id}")
    Approval get(@PathVariable UUID id) {
        currentActor.get().requireAny(Role.FINANCE_OPERATOR, Role.APPROVER);
        return approvals.get(new ApprovalId(id));
    }

    @PostMapping("/{id}/approve")
    Approval approve(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return approvals.approve(new ApprovalId(id), body.reason(), key, currentActor.get());
    }

    @PostMapping("/{id}/reject")
    Approval reject(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return approvals.reject(new ApprovalId(id), body.reason(), key, currentActor.get());
    }

    @PostMapping("/{id}/cancel")
    Approval cancel(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key) {
        var actor = currentActor.get();
        actor.requireAny(Role.FINANCE_OPERATOR);
        return approvals.cancel(new ApprovalId(id), key, actor);
    }

    @PostMapping("/{id}/execute")
    Approval execute(@PathVariable UUID id, @RequestHeader(REQUEST_KEY) String key) {
        return approvals.execute(new ApprovalId(id), key, currentActor.get());
    }
}
