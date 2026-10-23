-- PR-002 technical design candidate, 2026-10-20. NOT YET EXECUTED ON POSTGRES.
-- Requires already applied V1__bootstrap.sql (schema infrastructure).
-- Cursor: copy to src/main/resources/db/migration after review, run real Flyway/Testcontainers.
-- Do NOT add tables for Wallet, Loyalty or Billing here.

CREATE SCHEMA IF NOT EXISTS identity;
CREATE SCHEMA IF NOT EXISTS organizations;
CREATE SCHEMA IF NOT EXISTS customers;

-- Staff accounts are not customer identities. Authentication by username/password only.
CREATE TABLE identity.staff_user (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    username_normalized text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','DISABLED')),
    failed_login_count integer NOT NULL DEFAULT 0 CHECK (failed_login_count BETWEEN 0 AND 100000),
    locked_until timestamptz,
    password_changed_at timestamptz NOT NULL DEFAULT now(),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_staff_username CHECK (
       char_length(username_normalized) BETWEEN 3 AND 64
       AND username_normalized ~ '^[a-z0-9][a-z0-9._-]*$'
    ),
    CONSTRAINT ck_staff_password_hash CHECK (char_length(password_hash) BETWEEN 45 AND 256)
);

-- Authenticated staff session, random bearer token itself is NEVER stored.
CREATE TABLE identity.staff_session (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    staff_user_id uuid NOT NULL REFERENCES identity.staff_user(id),
    token_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(token_sha256) = 32),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CONSTRAINT ck_staff_session_expiry CHECK (expires_at > created_at)
);
CREATE INDEX idx_staff_session_live ON identity.staff_session(staff_user_id, expires_at) WHERE revoked_at IS NULL;

-- MFA enrollment and replay-safe TOTP step counter.
-- Encrypted secret is AES-256-GCM envelope; key comes from server environment.
CREATE TABLE identity.mfa_totp (
    staff_user_id uuid PRIMARY KEY REFERENCES identity.staff_user(id),
    secret_ciphertext bytea NOT NULL,
    encryption_key_version integer NOT NULL CHECK (encryption_key_version > 0),
    state text NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','ACTIVE')),
    last_accepted_step bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    confirmed_at timestamptz,
    CONSTRAINT ck_totp_ciphertext CHECK (octet_length(secret_ciphertext) >= 29),
    CONSTRAINT ck_totp_state CHECK (
      (state = 'PENDING' AND confirmed_at IS NULL)
      OR (state = 'ACTIVE' AND confirmed_at IS NOT NULL)
    )
);

-- Short step-up authorization, additional to (never instead of) staff session.
CREATE TABLE identity.admin_grant (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    staff_session_id uuid NOT NULL REFERENCES identity.staff_session(id),
    token_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(token_sha256) = 32),
    scope_type text NOT NULL CHECK (scope_type IN ('PLATFORM', 'ORGANIZATION')),
    organization_id uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    CONSTRAINT ck_admin_grant_scope CHECK (
       (scope_type = 'PLATFORM' AND organization_id IS NULL)
       OR (scope_type = 'ORGANIZATION' AND organization_id IS NOT NULL)
    ),
    CONSTRAINT ck_admin_grant_expiry CHECK (expires_at > created_at AND expires_at <= created_at + interval '10 minutes')
);
CREATE INDEX idx_admin_grant_session ON identity.admin_grant(staff_session_id, expires_at) WHERE revoked_at IS NULL;

-- A platform role can be provisioned ONLY via explicit secure operator bootstrap.
CREATE TABLE identity.platform_role (
    staff_user_id uuid PRIMARY KEY REFERENCES identity.staff_user(id),
    role text NOT NULL DEFAULT 'PLATFORM_ADMIN' CHECK (role = 'PLATFORM_ADMIN'),
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','REVOKED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz
);

-- Same INN can legally identify several separately isolated platform organizations.
CREATE TABLE organizations.organization (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    inn text NOT NULL CHECK (inn ~ '^([0-9]{10}|[0-9]{12})$'),
    legal_name text NOT NULL CHECK (char_length(btrim(legal_name)) BETWEEN 1 AND 300),
    display_name text NOT NULL CHECK (char_length(btrim(display_name)) BETWEEN 1 AND 150),
    contact_name text NOT NULL CHECK (char_length(btrim(contact_name)) BETWEEN 1 AND 150),
    contact_email text NOT NULL CHECK (char_length(btrim(contact_email)) BETWEEN 3 AND 254),
    timezone_id text NOT NULL CHECK (char_length(timezone_id) BETWEEN 1 AND 100),
    applicant_user_id uuid NOT NULL REFERENCES identity.staff_user(id),
    approval_status text NOT NULL DEFAULT 'SUBMITTED'
      CHECK (approval_status IN ('SUBMITTED','APPROVED','REJECTED','SUSPENDED')),
    approval_reason text,
    approved_by uuid REFERENCES identity.staff_user(id),
    approved_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    CONSTRAINT ck_organization_approved_consistency CHECK (
       (approval_status = 'APPROVED' OR approval_status = 'SUSPENDED') IS FALSE
       OR (approved_by IS NOT NULL AND approved_at IS NOT NULL)
    )
);
CREATE INDEX idx_organization_inn ON organizations.organization(inn); -- intentionally NOT UNIQUE
CREATE INDEX idx_organization_applicant ON organizations.organization(applicant_user_id, created_at DESC);
CREATE INDEX idx_organization_approval ON organizations.organization(approval_status, created_at);

CREATE TABLE organizations.location (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id uuid NOT NULL REFERENCES organizations.organization(id),
    name text NOT NULL CHECK (char_length(btrim(name)) BETWEEN 1 AND 150),
    address_text text NOT NULL CHECK (char_length(btrim(address_text)) BETWEEN 1 AND 500),
    lifecycle_status text NOT NULL DEFAULT 'NEW' CHECK (lifecycle_status IN ('NEW','ACTIVE','ARCHIVED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    archived_at timestamptz,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (organization_id, id),
    CONSTRAINT ck_location_archived_at CHECK ((lifecycle_status = 'ARCHIVED') = (archived_at IS NOT NULL))
);
CREATE INDEX idx_location_by_org ON organizations.location(organization_id, lifecycle_status, created_at);

-- One staff user may have both roles in one org, and different roles in many orgs.
CREATE TABLE organizations.staff_role (
    organization_id uuid NOT NULL REFERENCES organizations.organization(id),
    staff_user_id uuid NOT NULL REFERENCES identity.staff_user(id),
    role text NOT NULL CHECK (role IN ('ADMIN','BARISTA')),
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','REVOKED')),
    granted_by_user_id uuid REFERENCES identity.staff_user(id),
    created_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz,
    PRIMARY KEY (organization_id, staff_user_id, role),
    CONSTRAINT ck_staff_role_revocation CHECK (
       (status = 'ACTIVE' AND revoked_at IS NULL) OR
       (status = 'REVOKED' AND revoked_at IS NOT NULL)
    )
);
CREATE INDEX idx_staff_role_user ON organizations.staff_role(staff_user_id, status, organization_id);
CREATE INDEX idx_staff_role_active_admin ON organizations.staff_role(organization_id, role)
    WHERE status = 'ACTIVE';

-- Tenant-scoped FK checks prevent assigning users to another organization's location.
CREATE TABLE organizations.location_assignment (
    organization_id uuid NOT NULL,
    staff_user_id uuid NOT NULL,
    location_id uuid NOT NULL,
    role text NOT NULL DEFAULT 'BARISTA' CHECK (role = 'BARISTA'),
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','INACTIVE')),
    created_at timestamptz NOT NULL DEFAULT now(),
    deactivated_at timestamptz,
    PRIMARY KEY (organization_id, staff_user_id, location_id),
    CONSTRAINT fk_location_assignment_role FOREIGN KEY (organization_id, staff_user_id, role)
        REFERENCES organizations.staff_role (organization_id, staff_user_id, role),
    CONSTRAINT fk_location_assignment_location FOREIGN KEY (organization_id, location_id)
        REFERENCES organizations.location(organization_id, id),
    CONSTRAINT ck_assignment_deactivation CHECK (
       (status = 'ACTIVE' AND deactivated_at IS NULL) OR
       (status = 'INACTIVE' AND deactivated_at IS NOT NULL)
    )
);
CREATE INDEX idx_location_assignment_location ON organizations.location_assignment(organization_id, location_id, status);

-- Only SHA-256 of a 256-bit invitation bearer secret is stored.
CREATE TABLE organizations.invitation (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id uuid NOT NULL REFERENCES organizations.organization(id),
    inviter_user_id uuid NOT NULL REFERENCES identity.staff_user(id),
    token_sha256 bytea NOT NULL UNIQUE CHECK (octet_length(token_sha256) = 32),
    role text NOT NULL CHECK (role IN ('ADMIN','BARISTA')),
    location_id uuid,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','ACCEPTED','REVOKED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL DEFAULT (now() + interval '24 hours'),
    accepted_by_user_id uuid REFERENCES identity.staff_user(id),
    accepted_at timestamptz,
    revoked_at timestamptz,
    CONSTRAINT fk_invitation_location FOREIGN KEY (organization_id,location_id)
        REFERENCES organizations.location (organization_id,id),
    CONSTRAINT ck_invitation_role_location CHECK (
       (role = 'ADMIN' AND location_id IS NULL) OR
       (role = 'BARISTA' AND location_id IS NOT NULL)
    ),
    CONSTRAINT ck_invitation_ttl CHECK (
       expires_at > created_at AND expires_at <= created_at + interval '24 hours'
    ),
    CONSTRAINT ck_invitation_lifecycle CHECK (
       (status = 'PENDING' AND accepted_at IS NULL AND accepted_by_user_id IS NULL AND revoked_at IS NULL)
       OR (status = 'ACCEPTED' AND accepted_at IS NOT NULL AND accepted_by_user_id IS NOT NULL AND revoked_at IS NULL)
       OR (status = 'REVOKED' AND accepted_at IS NULL AND accepted_by_user_id IS NULL AND revoked_at IS NOT NULL)
    )
);
CREATE INDEX idx_invitation_org_pending ON organizations.invitation(organization_id, expires_at)
    WHERE status = 'PENDING';

-- Phone verified customers only; no public create/join endpoint in PR-002.
-- Ciphertext: AES-256-GCM envelope, HMAC: key-separated HMAC-SHA256 over normalized E.164.
CREATE TABLE customers.customer (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    phone_lookup_hmac bytea,
    phone_ciphertext bytea,
    phone_crypto_key_version integer,
    phone_verified_at timestamptz,
    display_name text,
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','ANONYMIZED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_customer_phone_state CHECK (
       (status = 'ACTIVE'
         AND phone_lookup_hmac IS NOT NULL
         AND octet_length(phone_lookup_hmac) = 32
         AND phone_ciphertext IS NOT NULL
         AND octet_length(phone_ciphertext) >= 29
         AND phone_crypto_key_version IS NOT NULL
         AND phone_crypto_key_version > 0
         AND phone_verified_at IS NOT NULL)
       OR (status = 'ANONYMIZED'
         AND phone_lookup_hmac IS NULL AND phone_ciphertext IS NULL
         AND phone_crypto_key_version IS NULL AND display_name IS NULL)
    ),
    CONSTRAINT ck_customer_name_len CHECK (
       display_name IS NULL OR char_length(btrim(display_name)) BETWEEN 1 AND 100
    )
);
CREATE UNIQUE INDEX uq_customer_phone_lookup ON customers.customer(phone_lookup_hmac)
    WHERE phone_lookup_hmac IS NOT NULL;

-- Per-tenant participation; freeze never alters historic Loyalty ledger.
CREATE TABLE customers.membership (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id uuid NOT NULL REFERENCES organizations.organization(id),
    customer_id uuid NOT NULL REFERENCES customers.customer(id),
    state text NOT NULL DEFAULT 'ACTIVE' CHECK (state IN ('ACTIVE','FROZEN')),
    joined_at timestamptz NOT NULL DEFAULT now(),
    frozen_at timestamptz,
    freeze_reason text CHECK (freeze_reason IN ('CUSTOMER_REQUEST','LEGAL_REVIEW','SECURITY')),
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    UNIQUE (organization_id,customer_id),
    UNIQUE (organization_id,id),
    CONSTRAINT ck_membership_freeze CHECK (
      (state = 'ACTIVE' AND frozen_at IS NULL AND freeze_reason IS NULL) OR
      (state = 'FROZEN' AND frozen_at IS NOT NULL AND freeze_reason IS NOT NULL)
    )
);
CREATE INDEX idx_membership_customer ON customers.membership(customer_id,organization_id);
CREATE INDEX idx_membership_org_state ON customers.membership(organization_id,state,joined_at);

-- APPEND ONLY admin/security audit; never store PII, hashes, passwords or OTP.
CREATE TABLE infrastructure.audit_event (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id uuid REFERENCES organizations.organization(id),
    actor_user_id uuid REFERENCES identity.staff_user(id),
    action text NOT NULL CHECK (char_length(action) BETWEEN 3 AND 100),
    target_type text NOT NULL CHECK (char_length(target_type) BETWEEN 3 AND 100),
    target_id uuid,
    correlation_id uuid NOT NULL,
    metadata jsonb NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metadata)='object'),
    occurred_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX idx_audit_event_org_time ON infrastructure.audit_event(organization_id,occurred_at DESC,id);
CREATE INDEX idx_audit_event_actor_time ON infrastructure.audit_event(actor_user_id,occurred_at DESC,id);

CREATE FUNCTION infrastructure.reject_audit_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'audit_event is append-only';
END;
$$;
CREATE TRIGGER trg_audit_update BEFORE UPDATE ON infrastructure.audit_event
    FOR EACH ROW EXECUTE FUNCTION infrastructure.reject_audit_mutation();
CREATE TRIGGER trg_audit_delete BEFORE DELETE ON infrastructure.audit_event
    FOR EACH ROW EXECUTE FUNCTION infrastructure.reject_audit_mutation();

-- Deliberately absent in PR-002:
-- * Billing trial/activation or subscription operational checks
-- * Loyalty domain 7-table baseline and cross-module FKs
-- * infrastructure.outbox_event
-- * Wallet, SMS OTP tables/provider, phone change/recovery endpoints
-- * Foreign key from identity.admin_grant.organization_id to organizations.organization
--   because grants can be created only after organization existence is checked by service;
--   the SQL FK is added below, after organizations.organization exists.
ALTER TABLE identity.admin_grant ADD CONSTRAINT fk_admin_grant_organization
    FOREIGN KEY (organization_id) REFERENCES organizations.organization(id);
