package dev.loyalty.platform.infrastructure.outbox.api;

import java.util.UUID;

import tools.jackson.databind.JsonNode;

public record OutboxEventDraft(
        UUID eventId,
        UUID organizationId,
        String producer,
        String aggregateType,
        UUID aggregateId,
        String eventType,
        int schemaVersion,
        JsonNode payload,
        UUID correlationId) {
}
