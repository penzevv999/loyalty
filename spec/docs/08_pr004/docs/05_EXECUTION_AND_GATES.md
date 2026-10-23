# 05 — Implementation sequence, evidence and release gates

## 004-A — V4 schema only

- Preserve old Flyway migrations and checksums; add **only** `src/main/resources/db/migration/V4__loyalty_engine.sql`, copied byte-identically from the PR-004 candidate.
- Apply to **clean PostgreSQL 17 Testcontainers** with V1/V2/V3 already loaded in one Flyway history. Verify actual constraints and triggers in PostgreSQL catalogs.
- Validate no duplicate Outbox definition; seven Loyalty tables and five V2 relationship FKs are present.

## 004-B — FK/catalog integration

Implement catalog tests and scope/tenant negative fixtures (LDB-01–LDB-23). Use V2 entity SQL constraints and ownership exactly; do not invent fake membership placeholders bypassing the real FK. Assert rejecting **the intended FK**.

## 004-C — Historic invariants

Implement LDB-24–LDB-43. Exercise existing ERD-02 triggers as real DB statements, verify before/after values. Do not introduce business engine APIs. Test combined transaction with V3 OutboxWriter using a **test-only caller**.

## 004-D — Regression and review gate

- Update old FlywayHealthIT or SchemaStructureIT expectations of version count/object set: 4 migrations, Loyalty schema/7 tables, without removing PR002/003 coverage.
- `./gradlew clean test bootJar` with PostgreSQL 17/Testcontainers; retain PR001 prod guard, PR002 security/tenant tests, PR003 outbox concurrency tests.
- Confirm Boot Jar main class `dev.loyalty.platform.LoyaltyPlatformApplication`; production dispatcher remains off and no new Loyalty controller/REST.
- Provide migration/candidate SHA-256, list files changed, exact PASS counts and `LDB-01..44` matrix; then stop for Codex review.

## Blockers and non-blockers

**Blocks PR-004:** DDL errors, V1/V2/V3 checksum changes, any cross-org FK bypass, missing history/immutability trigger, trigger silently corrupting projections, duplicated Outbox, tests not run locally, missing required LDB evidence, unwanted production command/API.

**Not a PR-004 requirement:** fully implemented idempotent HTTP purchase, reward redemption, late debt reducer, production consumer adapters, Wallet provider, separate DB app/migration roles. These will have separate gated implementation before real customer usage. Do not mask this debt or call schema-only PR production ready.

**Codex sandbox:** if Docker/Gradle unavailable to Codex, distinguish that from defects; Cursor's fresh local DB evidence is relevant but must not be labelled independent.
