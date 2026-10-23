package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.time.Instant;

public record OutboxBacklog(int pending, int published, int dead, Instant oldestPendingCreatedAt) {
}
