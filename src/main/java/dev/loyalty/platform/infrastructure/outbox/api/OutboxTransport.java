package dev.loyalty.platform.infrastructure.outbox.api;

public interface OutboxTransport {

    void deliver(OutboxMessage message) throws OutboxDeliveryException;
}
