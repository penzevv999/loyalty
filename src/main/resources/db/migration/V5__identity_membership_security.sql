-- PR-006-B1 additive Identity security state. Does not change loyalty tables or V1-V4.

CREATE TABLE identity.membership_credential (
    credential_id uuid PRIMARY KEY,
    organization_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    key_algorithm text NOT NULL CHECK (key_algorithm = 'Ed25519'),
    verification_key bytea NOT NULL CHECK (octet_length(verification_key) BETWEEN 32 AND 128),
    epoch bigint NOT NULL CHECK (epoch >= 1),
    status text NOT NULL CHECK (status IN ('ACTIVE', 'REVOKED')),
    revoked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT uq_membership_credential_binding UNIQUE (credential_id, organization_id, membership_id),
    CONSTRAINT fk_membership_credential_membership FOREIGN KEY (organization_id, membership_id)
        REFERENCES customers.membership (organization_id, id),
    CONSTRAINT ck_membership_credential_revocation CHECK (
        (status = 'ACTIVE' AND revoked_at IS NULL)
        OR (status = 'REVOKED' AND revoked_at IS NOT NULL)
    )
);

CREATE INDEX idx_membership_credential_member
    ON identity.membership_credential (organization_id, membership_id, status);

CREATE TABLE identity.credential_challenge (
    challenge_id uuid PRIMARY KEY,
    nonce_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(nonce_sha256) = 32),
    organization_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    credential_id uuid NOT NULL,
    credential_epoch bigint NOT NULL CHECK (credential_epoch >= 1),
    purpose text NOT NULL CHECK (purpose = 'PRESENT_MEMBERSHIP'),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    consumed_at timestamptz,
    CONSTRAINT fk_credential_challenge_membership FOREIGN KEY (organization_id, membership_id)
        REFERENCES customers.membership (organization_id, id),
    CONSTRAINT fk_credential_challenge_credential FOREIGN KEY (credential_id, organization_id, membership_id)
        REFERENCES identity.membership_credential (credential_id, organization_id, membership_id),
    CONSTRAINT ck_credential_challenge_expiry CHECK (expires_at > issued_at),
    CONSTRAINT ck_credential_challenge_consumed CHECK (consumed_at IS NULL OR consumed_at >= issued_at)
);

CREATE INDEX idx_credential_challenge_pending
    ON identity.credential_challenge (organization_id, membership_id, credential_id, purpose, expires_at)
    WHERE consumed_at IS NULL;

CREATE TABLE identity.member_context (
    id uuid PRIMARY KEY,
    token_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(token_sha256) = 32),
    organization_id uuid NOT NULL,
    location_id uuid NOT NULL,
    membership_id uuid NOT NULL,
    staff_user_id uuid NOT NULL REFERENCES identity.staff_user (id),
    staff_session_id uuid NOT NULL REFERENCES identity.staff_session (id),
    credential_id uuid NOT NULL,
    credential_epoch bigint NOT NULL CHECK (credential_epoch >= 1),
    issued_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CONSTRAINT fk_member_context_membership FOREIGN KEY (organization_id, membership_id)
        REFERENCES customers.membership (organization_id, id),
    CONSTRAINT fk_member_context_location FOREIGN KEY (organization_id, location_id)
        REFERENCES organizations.location (organization_id, id),
    CONSTRAINT fk_member_context_credential FOREIGN KEY (credential_id, organization_id, membership_id)
        REFERENCES identity.membership_credential (credential_id, organization_id, membership_id),
    CONSTRAINT ck_member_context_expiry CHECK (expires_at > issued_at),
    CONSTRAINT ck_member_context_revoked CHECK (revoked_at IS NULL OR revoked_at >= issued_at)
);

CREATE UNIQUE INDEX uq_member_context_one_live
    ON identity.member_context (staff_session_id, membership_id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_member_context_expiry
    ON identity.member_context (expires_at);
