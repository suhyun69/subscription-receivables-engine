package com.example.subscription.integration.delivery;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

@Component
class ExternalSystemChannel implements DeliveryChannel {

    private final ObjectProvider<ExternalSystem> system;

    ExternalSystemChannel(ObjectProvider<ExternalSystem> system) {
        this.system = system;
    }

    @Override
    public Destination destination() {
        return Destination.EXTERNAL_SYSTEM;
    }

    @Override
    public boolean available() {
        return system.getIfAvailable() != null;
    }

    @Override
    public Runnable deliver(OutboxEvent event) {
        system.getObject().send(event);
        return () -> {
        };
    }
}
