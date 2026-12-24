package com.example.subscription.integration.notification;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.CustomerId;
import com.example.subscription.common.security.CurrentActor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 고객에게 보낸 안내의 조회. 고객은 본인이 받은 것만 본다. */
@RestController
class NotificationController {

    private final NotificationLog log;
    private final CurrentActor currentActor;

    NotificationController(NotificationLog log, CurrentActor currentActor) {
        this.log = log;
        this.currentActor = currentActor;
    }

    @GetMapping("/customers/{customerId}/notifications")
    List<SentNotice> list(@PathVariable UUID customerId) {
        var customer = new CustomerId(customerId);
        currentActor.get().requireAccessTo(customer);
        return log.findByCustomer(customer);
    }
}
