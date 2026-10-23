package dev.loyalty.platform.infrastructure.outbox.api;

import java.util.UUID;

public interface OutboxWriter {

    UUID append(OutboxEventDraft draft);
}
