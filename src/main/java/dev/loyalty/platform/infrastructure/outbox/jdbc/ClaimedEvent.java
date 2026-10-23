package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.time.Instant;
import java.util.UUID;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxMessage;
import tools.jackson.databind.JsonNode;

public record ClaimedEvent(
        UUID id,
        UUID organizationId,
        String producer,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        int schemaVersion,
        JsonNode payload,
        UUID correlationId,
        Instant createdAt,
        String leaseOwner,
        UUID leaseToken,
        Instant leaseUntil,
        int attemptCount) {

    public OutboxMessage message() {
        return new OutboxMessage(
                id,
                organizationId,
                producer,
                aggregateType,
                aggregateId,
                eventType,
                schemaVersion,
                payload,
                correlationId,
                createdAt);
    }
}
