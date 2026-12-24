package com.example.subscription.integration.inbox;

import java.util.List;

import com.example.subscription.common.security.CurrentActor;
import com.example.subscription.common.security.Role;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 외부에서 받은 메시지의 처리 상태. 조건이 없으면 사람이 봐야 할 목록이다. */
@RestController
@RequestMapping("/admin/inbox-events")
class InboxController {

    private final Inbox inbox;
    private final CurrentActor currentActor;

    InboxController(Inbox inbox, CurrentActor currentActor) {
        this.inbox = inbox;
        this.currentActor = currentActor;
    }

    @GetMapping
    List<InboxEntry> list(@RequestParam(defaultValue = "NEEDS_REVIEW") InboxStatus status) {
        currentActor.get().requireAny(Role.COLLECTION_OPERATOR, Role.FINANCE_OPERATOR);
        return inbox.findByStatus(status);
    }
}
