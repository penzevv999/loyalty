-- One staff-attested purchase permission per consumed customer QR.
-- The row is not a bearer credential and does not itself change the ledger.
-- Loyalty Core still owns loyalty.operation, the ledger, and the outbox.

CREATE TABLE loyalty.manual_purchase_policy (
    organization_id uuid PRIMARY KEY
        REFERENCES organizations.organization (id),
    currency_code text NOT NULL CHECK (currency_code = 'RUB'),
    max_check_kopeks bigint NOT NULL CHECK (max_check_kopeks > 0),
    max_staff_daily_kopeks bigint NOT NULL CHECK (max_staff_daily_kopeks > 0),
    max_membership_daily_kopeks bigint NOT NULL CHECK (max_membership_daily_kopeks > 0),
    min_interval interval NOT NULL CHECK (min_interval >= interval '0'),
    updated_at timestamptz NOT NULL DEFAULT now(),
    updated_by_user_id uuid NOT NULL REFERENCES identity.staff_user (id)
);

CREATE TABLE loyalty.purchase_authorization (
    id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    location_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    customer_id uuid NOT NULL,
    staff_user_id uuid NOT NULL REFERENCES identity.staff_user (id),
    staff_session_id uuid NOT NULL REFERENCES identity.staff_session (id),
    qr_presentation_id uuid NOT NULL UNIQUE
        REFERENCES customers.customer_qr_presentation (presentation_id),
    source text NOT NULL CHECK (source = 'STAFF_ATTESTED'),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    completed_at timestamptz,
    cancelled_at timestamptz,
    expired_at timestamptz,
    operation_id uuid,
    idempotency_key text,
    request_hash bytea,
    gross_kopeks bigint,
    program_type text,
    response_snapshot jsonb,
    CONSTRAINT fk_purchase_auth_location
        FOREIGN KEY (organization_id, location_id)
        REFERENCES organizations.location (organization_id, id),
    CONSTRAINT fk_purchase_auth_membership
        FOREIGN KEY (organization_id, membership_id, customer_id)
        REFERENCES customers.membership (organization_id, id, customer_id),
    CONSTRAINT fk_purchase_auth_operation
        FOREIGN KEY (organization_id, operation_id)
        REFERENCES loyalty.operation (organization_id, id),
    CONSTRAINT ck_purchase_auth_ttl
        CHECK (expires_at = created_at + interval '5 minutes'),
    CONSTRAINT ck_purchase_auth_amount
        CHECK (gross_kopeks IS NULL OR gross_kopeks > 0),
    CONSTRAINT ck_purchase_auth_hash
        CHECK (request_hash IS NULL OR octet_length(request_hash) = 32),
    CONSTRAINT ck_purchase_auth_key
        CHECK (idempotency_key IS NULL OR char_length(idempotency_key) BETWEEN 1 AND 128),
    CONSTRAINT ck_purchase_auth_program
        CHECK (program_type IS NULL OR program_type IN ('POINTS', 'STAMPS')),
    CONSTRAINT ck_purchase_auth_snapshot
        CHECK (response_snapshot IS NULL OR jsonb_typeof(response_snapshot) = 'object'),
    CONSTRAINT ck_purchase_auth_state CHECK (
        (status = 'ACTIVE'
            AND completed_at IS NULL AND cancelled_at IS NULL AND expired_at IS NULL
            AND operation_id IS NULL AND idempotency_key IS NULL AND request_hash IS NULL
            AND gross_kopeks IS NULL AND program_type IS NULL AND response_snapshot IS NULL)
        OR
        (status = 'COMPLETED'
            AND completed_at IS NOT NULL AND cancelled_at IS NULL AND expired_at IS NULL
            AND operation_id IS NOT NULL AND idempotency_key IS NOT NULL AND request_hash IS NOT NULL
            AND gross_kopeks IS NOT NULL AND program_type IS NOT NULL AND response_snapshot IS NOT NULL)
        OR
        (status = 'CANCELLED'
            AND cancelled_at IS NOT NULL AND completed_at IS NULL AND expired_at IS NULL
            AND operation_id IS NULL AND gross_kopeks IS NULL AND response_snapshot IS NULL)
        OR
        (status = 'EXPIRED'
            AND expired_at IS NOT NULL AND completed_at IS NULL AND cancelled_at IS NULL
            AND operation_id IS NULL AND gross_kopeks IS NULL AND response_snapshot IS NULL)
    )
);

-- One open permission per browser session. A second scan waits or is rejected.
CREATE UNIQUE INDEX uq_purchase_auth_one_active_session
    ON loyalty.purchase_authorization (staff_session_id)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_purchase_auth_staff_day
    ON loyalty.purchase_authorization (organization_id, staff_user_id, completed_at)
    WHERE status = 'COMPLETED';

CREATE INDEX idx_purchase_auth_member_day
    ON loyalty.purchase_authorization (organization_id, membership_id, completed_at)
    WHERE status = 'COMPLETED';
