package com.example.subscription.integration.delivery;

import java.util.List;
import java.util.UUID;

import com.example.subscription.common.id.EventId;
import com.example.subscription.common.security.CurrentActor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 외부 전달의 진행 상태와 담당자 목록. */
@RestController
@RequestMapping("/admin/deliveries")
class DeliveryController {

    private static final String REQUEST_KEY = "Idempotency-Key";

    private final DeliveryDesk desk;
    private final CurrentActor currentActor;

    DeliveryController(DeliveryDesk desk, CurrentActor currentActor) {
        this.desk = desk;
        this.currentActor = currentActor;
    }

    record Reason(String reason) {
    }

    /** 조건이 없으면 담당자가 처리할 목록이다. */
    @GetMapping
    List<Delivery> list(@RequestParam(defaultValue = "DEAD") DeliveryStatus status) {
        return desk.findByStatus(status, currentActor.get());
    }

    @GetMapping(params = "aggregateId")
    List<Delivery> ofAggregate(@RequestParam UUID aggregateId) {
        return desk.findByAggregate(aggregateId, currentActor.get());
    }

    @PostMapping("/{eventId}/{destination}/send-again")
    Delivery sendAgain(@PathVariable UUID eventId, @PathVariable Destination destination,
            @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return desk.sendAgain(new EventId(eventId), destination, body.reason(), key, currentActor.get());
    }

    @PostMapping("/{eventId}/{destination}/close")
    Delivery close(@PathVariable UUID eventId, @PathVariable Destination destination,
            @RequestHeader(REQUEST_KEY) String key, @RequestBody Reason body) {
        return desk.close(new EventId(eventId), destination, body.reason(), key, currentActor.get());
    }
}
