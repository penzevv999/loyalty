package dev.loyalty.platform.infrastructure.outbox.api;

public abstract class OutboxDeliveryException extends Exception {

    protected OutboxDeliveryException() {
        super(null, null, false, false);
    }
}
