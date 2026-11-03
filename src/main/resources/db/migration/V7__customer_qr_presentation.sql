-- Short-lived one-time customer QR presentations.
-- Only the SHA-256 of the 256-bit secret is stored. The raw payload is never persisted.

ALTER TABLE customers.customer_session
    ADD CONSTRAINT uq_customer_session_owner
    UNIQUE (id, customer_id, organization_id, membership_id);

ALTER TABLE customers.membership
    ADD CONSTRAINT uq_membership_owner
    UNIQUE (organization_id, id, customer_id);

CREATE TABLE customers.customer_qr_presentation (
    presentation_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    customer_id uuid NOT NULL REFERENCES customers.customer(id),
    membership_id uuid NOT NULL,
    customer_session_id uuid NOT NULL,
    token_hash bytea NOT NULL UNIQUE CHECK (octet_length(token_hash) = 32),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz,
    consumed_by_staff_session_id uuid REFERENCES identity.staff_session(id),
    consumed_at_location_id uuid,
    revoked_at timestamptz,
    CONSTRAINT fk_qr_session_owner
        FOREIGN KEY (customer_session_id, customer_id, organization_id, membership_id)
        REFERENCES customers.customer_session (id, customer_id, organization_id, membership_id),
    CONSTRAINT fk_qr_membership_owner
        FOREIGN KEY (organization_id, membership_id, customer_id)
        REFERENCES customers.membership (organization_id, id, customer_id),
    CONSTRAINT fk_qr_location
        FOREIGN KEY (organization_id, consumed_at_location_id)
        REFERENCES organizations.location (organization_id, id),
    CONSTRAINT ck_qr_window CHECK (expires_at > issued_at),
    CONSTRAINT ck_qr_consume_bundle CHECK (
        (consumed_at IS NULL
            AND consumed_by_staff_session_id IS NULL
            AND consumed_at_location_id IS NULL)
        OR
        (consumed_at IS NOT NULL
            AND consumed_by_staff_session_id IS NOT NULL
            AND consumed_at_location_id IS NOT NULL)
    )
);

-- One unconsumed, unrevoked presentation per customer session.
-- Expired rows stay in this index until issuance revokes them or retention deletes them.
CREATE UNIQUE INDEX uq_customer_qr_one_live_session
    ON customers.customer_qr_presentation (customer_session_id)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

CREATE INDEX idx_customer_qr_expires
    ON customers.customer_qr_presentation (expires_at)
    WHERE consumed_at IS NULL AND revoked_at IS NULL;

CREATE INDEX idx_customer_qr_issued
    ON customers.customer_qr_presentation (issued_at);
