# 00 — Scope, decisions and explicit exclusions

## Already accepted, not negotiable in PR-004

- `V1__bootstrap.sql` creates Infrastructure schema.
- `V2__identity_organizations_customers.sql` owns Identity, Organizations and Customers, including `customers.membership` with UNIQUE `(organization_id,id)` and `organizations.location` with UNIQUE `(organization_id,id)`.
- `V3__infrastructure_outbox.sql` owns the single `infrastructure.outbox_event` with its envelope and delivery lifecycle. Do not recreate or replace it.
- ERD-02 **v1.0** is the approved seven-table Loyalty baseline. ARCH-03 describes subsequent transactional algorithms. The SQL v0.3/v0.4/v0.5 testkits tested historical DDL, not the integrated V4 migration.
- PostgreSQL one DB, modular monolith, shared Spring JDBC transaction manager. Infrastructure owns Outbox; Loyalty owns Loyalty tables.

## PR-004 engineering decisions

| ID | Decision | Rationale |
|---|---|---|
| LD-01 | New Flyway `V4__loyalty_engine.sql` after accepted V1–V3, one history | Preserve applied checksums and migration ownership |
| LD-02 | Exactly seven Loyalty tables, baseline keys/checks/indexes and triggers | No unproven expansion of ERD-02 |
| LD-03 | Remove old candidate's `CREATE TABLE infrastructure.outbox_event` | Infrastructure V3 already owns one Outbox |
| LD-04 | Keep SQL projection trigger `fn_apply_ledger_entry` and immutable guards from baseline | Preserve tested journal-to-account/lot behavior |
| LD-05 | Add exactly 5 integration FKs: program → organization; account and operation → tenant-scoped membership; operation → tenant-scoped Location and optional actor staff | Tenant-safe V2 integration missing in old baseline |
| LD-06 | No direct FK from Outbox to Loyalty | Outbox envelope is an independent event contract |
| LD-07 | No active-cycle partial UNIQUE index | Historic cycle reopening complicates cardinality; not yet modeled/verified |
| LD-08 | No application-facing business commands or REST in V4 | Business algorithm/reducer comes after schema PR |
| LD-09 | No RLS and no new PostgreSQL app/migration role migration in PR-004 | Requires cross-domain privilege architecture; do not claim DB role isolation achieved |
| LD-10 | All tests run against V1→V4, PostgreSQL 17/Testcontainers, not isolated old candidate alone | Reconcile V2 and V3 actual integration |

## Definition of "DDL ready"

The data model and listed database invariants are installable and verified. **NOT** sufficient to authorize purchases, redemptions, cancellations or customer data access. Runtime authorization, idempotent responses, causal debt settlement, stamp cycle reopening, expiry handling, OutboxWriter usage by actual business commands and actor permissions belong to a later phase.

## Risks to avoid

- A FK of `actor_user_id` verifies that staff exists, **not** that it has a tenant role or assignment.
- A tenant-scoped Membership FK verifies owner-scope, **not** ACTIVE state.
- Projection trigger rejects wrong sequence and updates `account.balance`, but a highly privileged SQL user can still directly update projected columns. DB role/privilege separation remains a pre-production gate.
- A unique operation idempotency index does not by itself implement exact replay response or concurrency-safe API behavior.
- Signed account balance (including negative debt) is intentional.
- No guarantee of ordering across Outbox aggregates is added here.
