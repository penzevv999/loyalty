package dev.loyalty.platform.infrastructure.outbox.jdbc;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;

import dev.loyalty.platform.infrastructure.outbox.api.OutboxDraftRejectedException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventConflictException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxEventDraft;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxTransactionRequiredException;
import dev.loyalty.platform.infrastructure.outbox.api.OutboxWriter;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public final class JdbcOutboxWriter implements OutboxWriter {

    public static final int MAX_PAYLOAD_UTF8_BYTES = 64 * 1024;

    private static final Pattern TOKEN = Pattern.compile("^[a-z][a-z0-9_.-]*$");

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public JdbcOutboxWriter(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public UUID append(OutboxEventDraft draft) {
        String payload = validatedPayload(draft);
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new OutboxTransactionRequiredException();
        }
        int inserted = jdbc.sql("""
                insert into infrastructure.outbox_event (
                    id, organization_id, producer, aggregate_type, aggregate_id,
                    event_type, schema_version, payload, correlation_id
                ) values (
                    :id, :organizationId, :producer, :aggregateType, :aggregateId,
                    :eventType, :schemaVersion, cast(:payload as jsonb), :correlationId
                )
                on conflict (id) do nothing
                """)
                .param("id", draft.eventId())
                .param("organizationId", draft.organizationId())
                .param("producer", draft.producer())
                .param("aggregateType", draft.aggregateType())
                .param("aggregateId", draft.aggregateId())
                .param("eventType", draft.eventType())
                .param("schemaVersion", draft.schemaVersion())
                .param("payload", payload)
                .param("correlationId", draft.correlationId())
                .update();
        if (inserted == 1) {
            return draft.eventId();
        }
        Boolean same = jdbc.sql("""
                select organization_id is not distinct from :organizationId
                   and producer = :producer
                   and aggregate_type = :aggregateType
                   and aggregate_id = :aggregateId
                   and event_type = :eventType
                   and schema_version = :schemaVersion
                   and payload = cast(:payload as jsonb)
                   and correlation_id is not distinct from :correlationId
                from infrastructure.outbox_event
                where id = :id
                """)
                .param("id", draft.eventId())
                .param("organizationId", draft.organizationId())
                .param("producer", draft.producer())
                .param("aggregateType", draft.aggregateType())
                .param("aggregateId", draft.aggregateId())
                .param("eventType", draft.eventType())
                .param("schemaVersion", draft.schemaVersion())
                .param("payload", payload)
                .param("correlationId", draft.correlationId())
                .query(Boolean.class)
                .optional()
                .orElse(false);
        if (Boolean.TRUE.equals(same)) {
            return draft.eventId();
        }
        throw new OutboxEventConflictException(draft.eventId());
    }

    private String validatedPayload(OutboxEventDraft draft) {
        if (draft == null || draft.eventId() == null || draft.aggregateId() == null) {
            throw new OutboxDraftRejectedException("FIELD");
        }
        requireToken(draft.producer(), 2, 64, "PRODUCER");
        requireToken(draft.aggregateType(), 3, 100, "AGGREGATE_TYPE");
        requireToken(draft.eventType(), 3, 160, "EVENT_TYPE");
        if (draft.schemaVersion() < 1) {
            throw new OutboxDraftRejectedException("SCHEMA_VERSION");
        }
        JsonNode payload = draft.payload();
        if (payload == null || !payload.isObject()) {
            throw new OutboxDraftRejectedException("PAYLOAD_NOT_OBJECT");
        }
        byte[] encoded = json.writeValueAsBytes(payload);
        if (encoded.length > MAX_PAYLOAD_UTF8_BYTES) {
            throw new OutboxDraftRejectedException("PAYLOAD_TOO_LARGE");
        }
        return new String(encoded, StandardCharsets.UTF_8);
    }

    private static void requireToken(String value, int min, int max, String code) {
        if (value == null || value.length() < min || value.length() > max || !TOKEN.matcher(value).matches()) {
            throw new OutboxDraftRejectedException(code);
        }
    }
}
