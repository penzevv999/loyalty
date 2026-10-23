# 03 — Boundaries and concurrency contracts (future engine, not PR-004 scope)

## Future complete business transaction

1. Resolve principal and server-side tenant/Location; verify staff role/assignment, Organization operational state and Membership ACTIVE.
2. Resolve idempotency scope/key/request hash. For repeated key + same payload return saved operation response; changed payload -> deterministic conflict. A unique index is only the DB prerequisite.
3. Acquire `loyalty.account` lock (`SELECT ... FOR UPDATE`) in stable order; for reward redemption lock corresponding reward. Never trust stale in-memory balances or races between two locations.
4. Apply rules of the correct immutable `program_version` and FEFO lots (valid at actual transaction time); insert operation and append-only ledger entries with sequential account_sequence. The trigger updates balance/version/lot remaining atomically.
5. Update stamp cycles/rewards explicitly within this transaction where appropriate; do not change historical redeemed reward into AVAILABLE after a late cancellation.
6. Append the stable event ID via **PR-003 OutboxWriter** inside the same caller write transaction. No transport call while the DB transaction is open.
7. COMMIT once. Subsequent async side effects are at-least-once and consumer-deduplicated.

## What PR-004 must (and must not) test

**Must:** Flyway V4, FK isolation, indexes and triggers, minimal ledger→projection updates, immutable history, rollback, a database-only collision/idempotency fixture, combined test-only write to a Loyalty table and V3 Outbox with rollback.

**Must not:** create production Java services `purchase`, `redeem`, `cancel`, `expire`; no REST/DTO, no billing operational checks, no wallet integration, no claim that all causal debt chains are validated in Java. Historical v0.3–v0.5 smoke SQL testkits may inform negative fixtures but cannot be presented as running the complete Loyalty application.

## Avoid misleading tests

A test that uses direct JDBC UPDATE to `loyalty.account.balance` might succeed under migration-level privileges. **Do not assert it is impossible** unless a separate, approved DB privilege scheme is implemented (outside PR-004). Similarly, tests of role checks must be added when actual Loyalty authorization is implemented, not by creating placeholder production service logic now.

## Multi-tenancy and transaction shape

V2 schema makes `(organization_id, membership_id)` and `(organization_id, location_id)` valid composite FK targets. Tests should always create two distinct organization IDs and two distinct memberships. Avoid using duplicated INN as a tenant key; Organization UUID is authoritative. Negative FK test must fail due to the intended constraint, not due to missing unrelated fixture data.
