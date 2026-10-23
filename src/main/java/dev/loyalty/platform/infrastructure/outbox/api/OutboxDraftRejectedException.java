package dev.loyalty.platform.infrastructure.outbox.api;

public final class OutboxDraftRejectedException extends IllegalArgumentException {

    public OutboxDraftRejectedException(String code) {
        super("Outbox event draft rejected: " + code);
    }
}
