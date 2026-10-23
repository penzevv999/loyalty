-- PR-003 architectural candidate / PostgreSQL 17 / 2026-10-21.
-- Cursor must copy this candidate unchanged to src/main/resources/db/migration/
-- V3__infrastructure_outbox.sql and execute via the project's EXISTING Flyway chain.
-- Assumes V1 bootstrap created infrastructure and V2 domain/audit objects.
-- No BEGIN/COMMIT wrapper: Flyway manages transaction.
-- This table is shared infrastructure, NOT an eighth Loyalty domain table.

CREATE TABLE infrastructure.outbox_event (
    id                 uuid PRIMARY KEY,
    organization_id    uuid,
    producer           text NOT NULL,
    aggregate_type     text NOT NULL,
    aggregate_id       uuid NOT NULL,
    event_type         text NOT NULL,
    schema_version     integer NOT NULL DEFAULT 1,
    payload            jsonb NOT NULL,
    correlation_id     uuid,
    created_at         timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_at       timestamptz,
    next_attempt_at    timestamptz NOT NULL DEFAULT clock_timestamp(),
    attempt_count      integer NOT NULL DEFAULT 0,
    lease_owner        text,
    lease_token        uuid,
    lease_until        timestamptz,
    dead_at            timestamptz,
    last_error_code    text,
    CONSTRAINT ck_outbox_producer CHECK (
        char_length(producer) BETWEEN 2 AND 64
        AND producer ~ '^[a-z][a-z0-9_.-]*$'
    ),
    CONSTRAINT ck_outbox_aggregate_type CHECK (
        char_length(aggregate_type) BETWEEN 3 AND 100
        AND aggregate_type ~ '^[a-z][a-z0-9_.-]*$'
    ),
    CONSTRAINT ck_outbox_event_type CHECK (
        char_length(event_type) BETWEEN 3 AND 160
        AND event_type ~ '^[a-z][a-z0-9_.-]*$'
    ),
    CONSTRAINT ck_outbox_schema_version CHECK (schema_version > 0),
    CONSTRAINT ck_outbox_payload_object CHECK (jsonb_typeof(payload) = 'object'),
    CONSTRAINT ck_outbox_attempts CHECK (attempt_count >= 0),
    CONSTRAINT ck_outbox_lease_all_or_none CHECK (
        (lease_owner IS NULL AND lease_token IS NULL AND lease_until IS NULL)
        OR
        (lease_owner IS NOT NULL AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
    ),
    CONSTRAINT ck_outbox_lease_owner CHECK (
        lease_owner IS NULL OR char_length(lease_owner) BETWEEN 1 AND 100
    ),
    CONSTRAINT ck_outbox_success_or_dead CHECK (
        published_at IS NULL OR dead_at IS NULL
    ),
    CONSTRAINT ck_outbox_finished_unleased CHECK (
        (published_at IS NULL AND dead_at IS NULL)
        OR (lease_owner IS NULL AND lease_token IS NULL AND lease_until IS NULL)
    ),
    CONSTRAINT ck_outbox_error_code CHECK (
        last_error_code IS NULL OR (
            char_length(last_error_code) BETWEEN 3 AND 64
            AND last_error_code ~ '^[A-Z][A-Z0-9_]*$'
        )
    )
);

-- Claim query filters due+available rows and orders deterministically.
CREATE INDEX idx_outbox_ready
    ON infrastructure.outbox_event (next_attempt_at, created_at, id)
    WHERE published_at IS NULL AND dead_at IS NULL;

-- Efficient recovery of expired claims and terminalization after MAX_ATTEMPTS.
CREATE INDEX idx_outbox_lease_until
    ON infrastructure.outbox_event (lease_until)
    WHERE published_at IS NULL AND dead_at IS NULL AND lease_until IS NOT NULL;

-- Operational inspection by tenant. No FK to organizations: infrastructure does
-- not own the tenant lifecycle; OutboxWriter enforces tenant/scope at boundary.
CREATE INDEX idx_outbox_org_created
    ON infrastructure.outbox_event (organization_id, created_at DESC, id);

COMMENT ON TABLE infrastructure.outbox_event IS
    'Shared transactional outbox: at-least-once transport, lease-fenced claims; infrastructure owned';
COMMENT ON COLUMN infrastructure.outbox_event.id IS
    'Stable logical event UUID supplied by producer; replay MUST reuse ID';
COMMENT ON COLUMN infrastructure.outbox_event.published_at IS
    'Transport durably accepted delivery; NOT proof of exactly-once downstream processing';
COMMENT ON COLUMN infrastructure.outbox_event.dead_at IS
    'Terminal delivery state requiring controlled operator recovery; never silently discard';

-- Envelope is immutable even though delivery columns change. Prevent accidental
-- payload/tenant/id rewrite and physical delete in PR-003; future retention must
-- be implemented via a separately reviewed migration/privileged procedure.
CREATE FUNCTION infrastructure.guard_outbox_envelope() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'outbox_event delete is forbidden'
            USING ERRCODE = '23514';
    END IF;
    IF ROW(NEW.id, NEW.organization_id, NEW.producer, NEW.aggregate_type,
           NEW.aggregate_id, NEW.event_type, NEW.schema_version, NEW.payload,
           NEW.correlation_id, NEW.created_at)
       IS DISTINCT FROM
       ROW(OLD.id, OLD.organization_id, OLD.producer, OLD.aggregate_type,
           OLD.aggregate_id, OLD.event_type, OLD.schema_version, OLD.payload,
           OLD.correlation_id, OLD.created_at) THEN
        RAISE EXCEPTION 'outbox_event envelope is immutable'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_outbox_guard_envelope
    BEFORE UPDATE OR DELETE ON infrastructure.outbox_event
    FOR EACH ROW EXECUTE FUNCTION infrastructure.guard_outbox_envelope();
