package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.time.Instant;
import java.util.UUID;

public record DeadEventView(
        UUID id,
        String producer,
        String eventType,
        int attemptCount,
        Instant nextAttemptAt,
        Instant leaseUntil,
        String lastErrorCode,
        Instant createdAt) {
}
