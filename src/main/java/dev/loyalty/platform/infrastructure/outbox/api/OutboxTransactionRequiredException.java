package dev.loyalty.platform.infrastructure.outbox.api;

public final class OutboxTransactionRequiredException extends RuntimeException {

    public OutboxTransactionRequiredException() {
        super("OutboxWriter requires an active write transaction");
    }
}
