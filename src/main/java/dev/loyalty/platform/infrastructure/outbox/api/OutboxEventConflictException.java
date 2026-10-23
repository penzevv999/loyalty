package dev.loyalty.platform.infrastructure.outbox.api;

import java.util.UUID;

public final class OutboxEventConflictException extends RuntimeException {

    public OutboxEventConflictException(UUID eventId) {
        super("Outbox event already exists with different contents: " + eventId);
    }
}
