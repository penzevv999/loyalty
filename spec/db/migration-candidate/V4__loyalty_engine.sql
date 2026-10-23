-- PR-004 V4 candidate / PostgreSQL 17 / 2026-10-21.
-- SOURCE: ERD-02 v1.0 baseline = V1__init_loyalty_schema.sql (7 Loyalty tables).
-- ADAPTATION: shared infrastructure.outbox_event from baseline REMOVED because PR-003 V3 owns it.
-- ADAPTATION: 5 tenant-aware / ownership FKs to already-installed PR-002 tables added below.
-- No BEGIN/COMMIT: Flyway owns the migration transaction.
-- PR-004 is DDL + database invariants only. It does not implement business commands.
-- DO NOT alter Flyway V1/V2/V3; copy this V4 as the sole new migration after review.

CREATE SCHEMA IF NOT EXISTS loyalty;

-- 1. Immutable rule snapshots. Application must prevent UPDATE to published rules.
CREATE TABLE loyalty.program_version (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id    uuid NOT NULL,
    version_number     integer NOT NULL CHECK (version_number > 0),
    program_type       text NOT NULL CHECK (program_type IN ('POINTS', 'STAMPS')),
    rules              jsonb NOT NULL CHECK (jsonb_typeof(rules) = 'object'),
    published_at       timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, version_number)
);

-- 2. One projected account per membership and asset type; signed debt is allowed.
-- Current balance is a projection of immutable ledger, NOT independent source of truth.
CREATE TABLE loyalty.account (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id    uuid NOT NULL,
    membership_id      uuid NOT NULL, -- Customers module owns this identity.
    asset_type         text NOT NULL CHECK (asset_type IN ('POINTS', 'STAMPS')),
    balance            bigint NOT NULL DEFAULT 0,
    version            bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    created_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, membership_id, asset_type),
    UNIQUE (organization_id, membership_id, id),
    UNIQUE (organization_id, id)
);

-- 3. Every business command (purchase, redeem, cancel, expiry) gets an operation.
CREATE TABLE loyalty.operation (
    id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id       uuid NOT NULL,
    membership_id         uuid NOT NULL,
    location_id           uuid,        -- optional for scheduled expiry
    actor_user_id         uuid,        -- optional for system operations
    program_version_id    uuid,
    kind                  text NOT NULL CHECK (
      kind IN ('PURCHASE', 'REWARD_ONLY', 'CANCEL', 'EXPIRE', 'ADJUST')
    ),
    status                text NOT NULL CHECK (status IN ('PENDING', 'COMPLETED', 'FAILED')),
    gross_kopeks          bigint CHECK (gross_kopeks IS NULL OR gross_kopeks >= 0),
    cash_kopeks           bigint CHECK (cash_kopeks IS NULL OR cash_kopeks >= 0),
    original_operation_id uuid,
    idempotency_scope     text,
    idempotency_key       text,
    request_hash          bytea,      -- hash of normalized request for key-reuse conflict
    response_snapshot     jsonb,      -- optional for exact repeat response
    cancel_reason         text,       -- mandatory for Org Admin; role checks in application
    created_at            timestamptz NOT NULL DEFAULT now(),
    committed_at          timestamptz,
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, membership_id, id),
    CONSTRAINT fk_loyalty_op_version FOREIGN KEY (organization_id, program_version_id)
      REFERENCES loyalty.program_version (organization_id, id),
    CONSTRAINT fk_loyalty_op_original FOREIGN KEY (organization_id, membership_id, original_operation_id)
      REFERENCES loyalty.operation (organization_id, membership_id, id),
    CONSTRAINT ck_loyalty_op_cancel_origin CHECK (
      kind <> 'CANCEL' OR original_operation_id IS NOT NULL
    ),
    CONSTRAINT ck_loyalty_op_completed_at CHECK (
      status <> 'COMPLETED' OR committed_at IS NOT NULL
    ),
    CONSTRAINT ck_loyalty_op_idempotency_pair CHECK (
      (idempotency_scope IS NULL) = (idempotency_key IS NULL)
      AND (idempotency_key IS NULL OR request_hash IS NOT NULL)
    ),
    CONSTRAINT ck_loyalty_op_nonnegative_cash CHECK (
      gross_kopeks IS NULL OR cash_kopeks IS NULL OR cash_kopeks <= gross_kopeks
    )
);
CREATE UNIQUE INDEX uq_loyalty_operation_idempotency
  ON loyalty.operation (organization_id, idempotency_scope, idempotency_key)
  WHERE idempotency_key IS NOT NULL;
CREATE UNIQUE INDEX uq_loyalty_single_completed_cancellation
  ON loyalty.operation (organization_id, original_operation_id)
  WHERE kind = 'CANCEL' AND status = 'COMPLETED';
CREATE INDEX idx_loyalty_operation_member_time
  ON loyalty.operation (organization_id, membership_id, created_at DESC);

-- 4. Points accrual lots: expiry and materialized remaining quantity.
CREATE TABLE loyalty.points_lot (
    id                    uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id       uuid NOT NULL,
    account_id            uuid NOT NULL,
    membership_id         uuid NOT NULL,
    origin_operation_id   uuid NOT NULL,
    original_quantity     bigint NOT NULL CHECK (original_quantity > 0),
    remaining_quantity    bigint NOT NULL CHECK (remaining_quantity >= 0),
    expires_at            timestamptz NOT NULL,
    state                 text NOT NULL DEFAULT 'ACTIVE'
      CHECK (state IN ('ACTIVE','EXPIRED','REVOKED')),
    created_at            timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, account_id, id),
    CONSTRAINT ck_points_lot_remaining CHECK (remaining_quantity <= original_quantity),
    CONSTRAINT ck_points_lot_inactive_empty CHECK (state = 'ACTIVE' OR remaining_quantity = 0),
    CONSTRAINT fk_points_lot_account FOREIGN KEY (organization_id, membership_id, account_id)
      REFERENCES loyalty.account (organization_id, membership_id, id),
    CONSTRAINT fk_points_lot_operation FOREIGN KEY (organization_id, membership_id, origin_operation_id)
      REFERENCES loyalty.operation (organization_id, membership_id, id)
);
CREATE INDEX idx_points_lot_fefo
  ON loyalty.points_lot (organization_id, account_id, expires_at, id)
  WHERE state = 'ACTIVE' AND remaining_quantity > 0;

-- 5. Stamp cycles bind thresholds to the rule version at cycle start.
-- Progress is a projection; it may become negative after cancellation/debt.
CREATE TABLE loyalty.stamp_cycle (
    id                   uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id      uuid NOT NULL,
    account_id           uuid NOT NULL,
    membership_id        uuid NOT NULL,
    program_version_id   uuid NOT NULL,
    ordinal              bigint NOT NULL CHECK (ordinal > 0),
    threshold            integer NOT NULL CHECK (threshold > 0),
    progress             bigint NOT NULL DEFAULT 0,
    status               text NOT NULL DEFAULT 'OPEN'
      CHECK (status IN ('OPEN','COMPLETED','REOPENED')),
    created_at           timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, account_id, id),
    UNIQUE (organization_id, membership_id, account_id, id),
    UNIQUE (organization_id, account_id, ordinal),
    CONSTRAINT fk_stamp_cycle_account FOREIGN KEY (organization_id, membership_id, account_id)
      REFERENCES loyalty.account (organization_id, membership_id, id),
    CONSTRAINT fk_stamp_cycle_version FOREIGN KEY (organization_id, program_version_id)
      REFERENCES loyalty.program_version (organization_id, id)
);
-- A late reversal may reopen an old historical cycle; whether multiple cycles can
-- concurrently be OPEN/REOPENED is a product/algorithm decision NOT yet settled.
-- Accordingly no incorrect UNIQUE active-cycle index is added here.

-- 6. Each achieved cycle grants at most one reward.
-- Historical reward lifecycle is also represented in the immutable ledger.
CREATE TABLE loyalty.reward (
    id                     uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id        uuid NOT NULL,
    account_id             uuid NOT NULL,
    membership_id          uuid NOT NULL,
    stamp_cycle_id         uuid NOT NULL,
    issued_operation_id    uuid NOT NULL,
    redeemed_operation_id  uuid,
    status                 text NOT NULL DEFAULT 'AVAILABLE'
      CHECK (status IN ('AVAILABLE','REDEEMED','REVOKED')),
    issued_at              timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, stamp_cycle_id),
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, account_id, id),
    CONSTRAINT fk_reward_cycle FOREIGN KEY (organization_id, membership_id, account_id, stamp_cycle_id)
      REFERENCES loyalty.stamp_cycle (organization_id, membership_id, account_id, id),
    CONSTRAINT fk_reward_issued_op FOREIGN KEY (organization_id, membership_id, issued_operation_id)
      REFERENCES loyalty.operation (organization_id, membership_id, id),
    CONSTRAINT fk_reward_redeemed_op FOREIGN KEY (organization_id, membership_id, redeemed_operation_id)
      REFERENCES loyalty.operation (organization_id, membership_id, id)
);

-- 7. Append-only business ledger: account_delta changes account.balance;
-- lot_delta changes the lot's materialized remaining_quantity, if applicable.
-- They differ when canceling a partially spent accrual or settling point debt.
-- nominal_quantity records the fact amount even if expired restoration yields 0.
CREATE TABLE loyalty.ledger_entry (
    id                 uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    organization_id    uuid NOT NULL,
    membership_id      uuid NOT NULL,
    operation_id       uuid NOT NULL,
    account_id         uuid NOT NULL,
    entry_type         text NOT NULL CHECK (entry_type IN (
      'POINTS_EARN','POINTS_SPEND','POINTS_EXPIRE',
      'POINTS_RESTORE','POINTS_EARN_REVERSE','POINTS_DEBT_CREATE',
      'POINTS_DEBT_OFFSET','POINTS_DEBT_RELEASE','POINTS_DEBT_RELEASE_EXPIRED',
      'STAMP_EARN','STAMP_EARN_REVERSE','STAMP_DEBT_OFFSET','STAMP_REWARD_CONSUME',
      'STAMP_REWARD_RELEASE','REWARD_ISSUE','REWARD_REDEEM','REWARD_REVOKE'
    )),
    nominal_quantity   bigint NOT NULL DEFAULT 0 CHECK (nominal_quantity >= 0),
    account_delta      bigint NOT NULL,
    lot_delta          bigint,
    points_lot_id      uuid,
    stamp_cycle_id     uuid,
    reward_id          uuid,
    reverses_entry_id  uuid,
    related_entry_id   uuid,     -- causal link to debt creation/offset or earlier entry
    account_sequence   bigint NOT NULL CHECK (account_sequence > 0),
    created_at         timestamptz NOT NULL DEFAULT now(),
    UNIQUE (organization_id, id),
    UNIQUE (organization_id, account_id, id),
    UNIQUE (organization_id, account_id, account_sequence),
    CONSTRAINT ck_ledger_lotdelta_requires_lot CHECK (
      (lot_delta IS NULL) = (points_lot_id IS NULL)
    ),
    CONSTRAINT fk_ledger_operation FOREIGN KEY
      (organization_id, membership_id, operation_id)
      REFERENCES loyalty.operation (organization_id, membership_id, id),
    CONSTRAINT fk_ledger_account FOREIGN KEY
      (organization_id, membership_id, account_id)
      REFERENCES loyalty.account (organization_id, membership_id, id),
    CONSTRAINT fk_ledger_lot FOREIGN KEY
      (organization_id, account_id, points_lot_id)
      REFERENCES loyalty.points_lot (organization_id, account_id, id),
    CONSTRAINT fk_ledger_cycle FOREIGN KEY
      (organization_id, account_id, stamp_cycle_id)
      REFERENCES loyalty.stamp_cycle (organization_id, account_id, id),
    CONSTRAINT fk_ledger_reward FOREIGN KEY
      (organization_id, account_id, reward_id)
      REFERENCES loyalty.reward (organization_id, account_id, id),
    CONSTRAINT fk_ledger_reversal FOREIGN KEY
      (organization_id, account_id, reverses_entry_id)
      REFERENCES loyalty.ledger_entry (organization_id, account_id, id),
    CONSTRAINT fk_ledger_related FOREIGN KEY
      (organization_id, account_id, related_entry_id)
      REFERENCES loyalty.ledger_entry (organization_id, account_id, id)
);
CREATE INDEX idx_loyalty_ledger_account_time
  ON loyalty.ledger_entry (organization_id, account_id, created_at DESC, id);
CREATE INDEX idx_loyalty_ledger_operation
  ON loyalty.ledger_entry (organization_id, operation_id);
CREATE INDEX idx_loyalty_ledger_causality
  ON loyalty.ledger_entry (organization_id, account_id, related_entry_id)
  WHERE related_entry_id IS NOT NULL;
CREATE INDEX idx_loyalty_ledger_lot
  ON loyalty.ledger_entry (organization_id, points_lot_id)
  WHERE points_lot_id IS NOT NULL;


-- PR-004 INTEGRATION DELTA against ERD-02 v1.0 baseline.
-- V2 guarantees customers.membership (organization_id, id) and
-- organizations.location (organization_id, id) UNIQUE, so both FKs enforce tenant.
-- No direct reference to outbox_event: OutboxWriter owns that boundary in PR-003.
ALTER TABLE loyalty.program_version
    ADD CONSTRAINT fk_loyalty_program_organization
    FOREIGN KEY (organization_id)
    REFERENCES organizations.organization (id);

ALTER TABLE loyalty.account
    ADD CONSTRAINT fk_loyalty_account_membership
    FOREIGN KEY (organization_id, membership_id)
    REFERENCES customers.membership (organization_id, id);

ALTER TABLE loyalty.operation
    ADD CONSTRAINT fk_loyalty_operation_membership
    FOREIGN KEY (organization_id, membership_id)
    REFERENCES customers.membership (organization_id, id);

ALTER TABLE loyalty.operation
    ADD CONSTRAINT fk_loyalty_operation_location
    FOREIGN KEY (organization_id, location_id)
    REFERENCES organizations.location (organization_id, id);

-- An operation actor is nullable for internal/scheduled work. Its existence is
-- database-protected, but an actor's tenant role and location assignment remain
-- future service-level authorization (an FK cannot establish runtime RBAC).
ALTER TABLE loyalty.operation
    ADD CONSTRAINT fk_loyalty_operation_actor
    FOREIGN KEY (actor_user_id)
    REFERENCES identity.staff_user (id);

-- Guard immutable business history and published rule versions even from
-- accidental application-side UPDATE/DELETE. Superusers can bypass controls.
CREATE OR REPLACE FUNCTION loyalty.fn_immutable_history() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'immutable history: %.%', TG_TABLE_SCHEMA, TG_TABLE_NAME
      USING ERRCODE = '23514';
END; $$;
CREATE TRIGGER trg_program_version_immutable
BEFORE UPDATE OR DELETE ON loyalty.program_version
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_immutable_history();
CREATE TRIGGER trg_ledger_immutable
BEFORE UPDATE OR DELETE ON loyalty.ledger_entry
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_immutable_history();

-- Protect immutable lot/cycle/reward identity while allowing projections to move.
CREATE OR REPLACE FUNCTION loyalty.fn_projection_identity_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
 IF TG_TABLE_NAME = 'points_lot' THEN
   IF (NEW.id,NEW.organization_id,NEW.account_id,NEW.membership_id,
       NEW.origin_operation_id,NEW.original_quantity,NEW.expires_at,NEW.created_at)
      IS DISTINCT FROM
      (OLD.id,OLD.organization_id,OLD.account_id,OLD.membership_id,
       OLD.origin_operation_id,OLD.original_quantity,OLD.expires_at,OLD.created_at)
   THEN RAISE EXCEPTION 'immutable points_lot identity'; END IF;
 ELSIF TG_TABLE_NAME = 'stamp_cycle' THEN
   IF (NEW.id,NEW.organization_id,NEW.account_id,NEW.membership_id,
       NEW.program_version_id,NEW.ordinal,NEW.threshold,NEW.created_at)
      IS DISTINCT FROM
      (OLD.id,OLD.organization_id,OLD.account_id,OLD.membership_id,
       OLD.program_version_id,OLD.ordinal,OLD.threshold,OLD.created_at)
   THEN RAISE EXCEPTION 'immutable stamp_cycle identity'; END IF;
 ELSIF TG_TABLE_NAME = 'reward' THEN
   IF (NEW.id,NEW.organization_id,NEW.account_id,NEW.membership_id,
       NEW.stamp_cycle_id,NEW.issued_operation_id,NEW.issued_at)
      IS DISTINCT FROM
      (OLD.id,OLD.organization_id,OLD.account_id,OLD.membership_id,
       OLD.stamp_cycle_id,OLD.issued_operation_id,OLD.issued_at)
   THEN RAISE EXCEPTION 'immutable reward identity'; END IF;
 END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER trg_points_lot_identity BEFORE UPDATE ON loyalty.points_lot
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_projection_identity_guard();
CREATE TRIGGER trg_stamp_cycle_identity BEFORE UPDATE ON loyalty.stamp_cycle
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_projection_identity_guard();
CREATE TRIGGER trg_reward_identity BEFORE UPDATE ON loyalty.reward
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_projection_identity_guard();

-- A finished operation is not rewritten, including idempotent stored responses.
CREATE OR REPLACE FUNCTION loyalty.fn_operation_guard() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
 IF TG_OP = 'DELETE' THEN
    IF OLD.status = 'COMPLETED' THEN
      RAISE EXCEPTION 'completed operation cannot be deleted';
    END IF;
    RETURN OLD;
 END IF;
 IF OLD.status = 'COMPLETED' THEN
    RAISE EXCEPTION 'completed operation cannot be changed';
 END IF;
 IF (NEW.id,NEW.organization_id,NEW.membership_id,NEW.original_operation_id,
     NEW.idempotency_scope,NEW.idempotency_key,NEW.request_hash)
    IS DISTINCT FROM
    (OLD.id,OLD.organization_id,OLD.membership_id,OLD.original_operation_id,
     OLD.idempotency_scope,OLD.idempotency_key,OLD.request_hash)
 THEN RAISE EXCEPTION 'immutable operation command identity'; END IF;
 RETURN NEW;
END; $$;
CREATE TRIGGER trg_operation_guard BEFORE UPDATE OR DELETE ON loyalty.operation
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_operation_guard();

-- All event projections update atomically with the immutable journal insert.
-- Service MUST lock account row, assign (account.version + 1), and insert entries
-- in deterministic order. Do not separately update account.balance/version.
CREATE OR REPLACE FUNCTION loyalty.fn_apply_ledger_entry() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    prior_sequence bigint;
BEGIN
    IF NEW.related_entry_id IS NOT NULL THEN
      SELECT account_sequence INTO prior_sequence
      FROM loyalty.ledger_entry
      WHERE organization_id=NEW.organization_id AND account_id=NEW.account_id
        AND id=NEW.related_entry_id;
      IF prior_sequence IS NULL OR prior_sequence >= NEW.account_sequence THEN
         RAISE EXCEPTION 'related ledger entry must precede current sequence';
      END IF;
    END IF;
    IF NEW.reverses_entry_id IS NOT NULL THEN
      SELECT account_sequence INTO prior_sequence
      FROM loyalty.ledger_entry
      WHERE organization_id=NEW.organization_id AND account_id=NEW.account_id
        AND id=NEW.reverses_entry_id;
      IF prior_sequence IS NULL OR prior_sequence >= NEW.account_sequence THEN
         RAISE EXCEPTION 'reversed ledger entry must precede current sequence';
      END IF;
    END IF;

    UPDATE loyalty.account
      SET balance = balance + NEW.account_delta,
          version = NEW.account_sequence
    WHERE organization_id=NEW.organization_id AND membership_id=NEW.membership_id
      AND id=NEW.account_id AND version=NEW.account_sequence - 1;
    IF NOT FOUND THEN
      RAISE EXCEPTION 'account ledger sequence mismatch; account=% seq=%',
        NEW.account_id, NEW.account_sequence USING ERRCODE = '23514';
    END IF;

    IF NEW.points_lot_id IS NOT NULL THEN
       UPDATE loyalty.points_lot
       SET remaining_quantity=remaining_quantity+NEW.lot_delta
       WHERE organization_id=NEW.organization_id AND account_id=NEW.account_id
         AND id=NEW.points_lot_id
         AND (NEW.lot_delta <= 0 OR (state='ACTIVE' AND expires_at > transaction_timestamp()));
       IF NOT FOUND THEN
         RAISE EXCEPTION 'invalid or expired lot change; lot=%', NEW.points_lot_id
           USING ERRCODE = '23514';
       END IF;
    END IF;
    RETURN NULL;
END; $$;
CREATE TRIGGER trg_apply_ledger_entry AFTER INSERT ON loyalty.ledger_entry
FOR EACH ROW EXECUTE FUNCTION loyalty.fn_apply_ledger_entry();


-- IMPORTANT non-DDL invariants / tasks for implementation:
-- 1) Published program rules and ledger entries must be immutable; enforce via
--    migration-level privileges/triggers, not merely application convention.
-- 2) For every command lock loyalty.account with SELECT ... FOR UPDATE before
--    inspecting spendable amounts/lots/rewards. Consistent lock ordering.
-- 3) Expire due points lots synchronously before a redemption or compute the
--    current spendable quantity from nonexpired lots; queue delay must not grant
--    use of expired points.
-- 4) In future business commands, account/lot/cycle/reward/ledger and the
--    EXISTING infrastructure.outbox_event (V3) must be written in ONE TX using
--    the PR-003 OutboxWriter (no Outbox DDL in this V4).
-- 5) Entry account_delta and lot_delta can differ for debt creation/settlement.
--    Trigger projects account/lot only; stamps/reward projections are updated
--    explicitly by service in same transaction, guarded by account lock.
--    Cross-time causal debt closure still needs a verified reducer and tests.
-- 6) V4 adds organization/tenant composite FKs to Membership and Location.
--    Runtime actor rights, membership ACTIVE and location ACTIVE remain PR-005 checks.
-- 7) Concurrent reward redemption must lock reward row as well; a cancellation
--    of already redeemed reward cannot change REDEEMED to AVAILABLE.
-- 8) This draft's idempotency scope, expiry handling, and point-reversal rules
--    need property-based and race-condition tests before production migration.
-- 9) The trigger updates aggregate projections, but insufficient to enforce
--    end-of-transaction causal reconciliation (especially late cancellations).
--    Do not approve v0.3 for production until reference reducer is validated.
-- 10) Baseline v0.3 SQL was exercised in historical PostgreSQL testkits;
--    this integrated V4 candidate must be tested on V1+V2+V3 via Flyway before acceptance.
