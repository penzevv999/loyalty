-- Unverified registration, customer sessions, trusted devices, and recovery.
-- V2 keeps verified phones on customers.customer. An ACTIVE customer may now exist
-- without those columns. An unverified number is stored only on the claim below
-- and does not occupy uq_customer_phone_lookup.

ALTER TABLE customers.customer DROP CONSTRAINT ck_customer_phone_state;

ALTER TABLE customers.customer ADD CONSTRAINT ck_customer_phone_state CHECK (
    (status = 'ACTIVE'
        AND (
            (phone_lookup_hmac IS NULL
                AND phone_ciphertext IS NULL
                AND phone_crypto_key_version IS NULL
                AND phone_verified_at IS NULL)
            OR
            (phone_lookup_hmac IS NOT NULL
                AND octet_length(phone_lookup_hmac) = 32
                AND phone_ciphertext IS NOT NULL
                AND octet_length(phone_ciphertext) >= 29
                AND phone_crypto_key_version IS NOT NULL
                AND phone_crypto_key_version > 0
                AND phone_verified_at IS NOT NULL)
        ))
    OR
    (status = 'ANONYMIZED'
        AND phone_lookup_hmac IS NULL
        AND phone_ciphertext IS NULL
        AND phone_crypto_key_version IS NULL
        AND display_name IS NULL)
);

CREATE TABLE customers.organization_enrollment (
    organization_id uuid PRIMARY KEY REFERENCES organizations.organization(id),
    code text NOT NULL UNIQUE CHECK (char_length(code) BETWEEN 22 AND 64),
    registration_enabled boolean NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE customers.unverified_contact_claim (
    id uuid PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES customers.customer(id),
    organization_id uuid NOT NULL REFERENCES organizations.organization(id),
    phone_lookup_hmac bytea NOT NULL CHECK (octet_length(phone_lookup_hmac) = 32),
    phone_ciphertext bytea NOT NULL CHECK (octet_length(phone_ciphertext) >= 29),
    phone_crypto_key_version integer NOT NULL CHECK (phone_crypto_key_version > 0),
    verification_state text NOT NULL DEFAULT 'UNVERIFIED' CHECK (verification_state = 'UNVERIFIED'),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_unverified_claim_customer ON customers.unverified_contact_claim(customer_id);

CREATE TABLE customers.registration_consent (
    customer_id uuid PRIMARY KEY REFERENCES customers.customer(id),
    accepted_at timestamptz NOT NULL
);

CREATE TABLE customers.customer_session (
    id uuid PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES customers.customer(id),
    organization_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    verifier_hash bytea NOT NULL UNIQUE CHECK (octet_length(verifier_hash) = 32),
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CONSTRAINT fk_customer_session_membership
        FOREIGN KEY (organization_id, membership_id)
        REFERENCES customers.membership (organization_id, id),
    CONSTRAINT ck_customer_session_window CHECK (expires_at > created_at)
);
CREATE INDEX idx_customer_session_customer ON customers.customer_session(customer_id, created_at DESC);

CREATE TABLE customers.trusted_device_grant (
    id uuid PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES customers.customer(id),
    organization_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    verifier_hash bytea NOT NULL UNIQUE CHECK (octet_length(verifier_hash) = 32),
    issued_at timestamptz NOT NULL,
    last_used_at timestamptz NOT NULL,
    idle_expires_at timestamptz NOT NULL,
    absolute_expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    replaced_by uuid,
    grace_until timestamptz,
    CONSTRAINT fk_trusted_device_membership
        FOREIGN KEY (organization_id, membership_id)
        REFERENCES customers.membership (organization_id, id),
    CONSTRAINT fk_trusted_device_successor
        FOREIGN KEY (replaced_by) REFERENCES customers.trusted_device_grant(id),
    CONSTRAINT ck_trusted_device_window CHECK (
        idle_expires_at > issued_at
        AND absolute_expires_at > issued_at
        AND absolute_expires_at >= idle_expires_at
    )
);
CREATE INDEX idx_trusted_device_customer ON customers.trusted_device_grant(customer_id, issued_at DESC);

CREATE TABLE customers.recovery_code (
    id uuid PRIMARY KEY,
    customer_id uuid NOT NULL REFERENCES customers.customer(id),
    verifier_hash bytea NOT NULL UNIQUE CHECK (octet_length(verifier_hash) = 32),
    created_at timestamptz NOT NULL,
    consumed_at timestamptz
);
CREATE INDEX idx_recovery_code_customer ON customers.recovery_code(customer_id, created_at DESC);

CREATE TABLE customers.recovery_attempt (
    id uuid PRIMARY KEY,
    ip_hmac bytea NOT NULL CHECK (octet_length(ip_hmac) = 32),
    outcome text NOT NULL CHECK (outcome IN ('FAIL', 'SUCCESS')),
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_recovery_attempt_ip ON customers.recovery_attempt(ip_hmac, occurred_at DESC);

CREATE TABLE customers.customer_security_event (
    id uuid PRIMARY KEY,
    organization_id uuid,
    customer_id uuid,
    action text NOT NULL CHECK (char_length(action) BETWEEN 3 AND 64),
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_customer_security_event_customer
    ON customers.customer_security_event(customer_id, occurred_at DESC);
