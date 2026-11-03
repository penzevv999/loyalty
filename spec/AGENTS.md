# AGENTS.md — historical instructions for PR-004 (Loyalty Engine DDL)

Этот файл описывает прежний этап PR-004. Он не задаёт текущий объём работ и не отменяет принятые PR-005, PR-007-B и PR-007-C.

Текущая точка входа: [корневой README](../README.md). Протокол customer QR: [docs/architecture/customer-qr.md](../docs/architecture/customer-qr.md). Каталог `spec/` — исторические пакеты, см. [spec/README.md](README.md).

Правила ниже сохранены как история этапа PR-004: V4-only DDL, запрет Loyalty REST в том PR и запрет правки V1–V3. Они не являются активным stage и не ограничивают уже принятый код следующих PR.

Architect: ChatGPT · Implementation: Cursor (code only) · Independent verification: Codex (READ-ONLY).

## Precedence
1. Approved business decisions / requirements in `spec/docs/01_requirements` and `spec/docs/05_handoff`.
2. Accepted ADR-0001, ADR-0002; ERD-02 v1.0; ARCH-03; API-01.
3. **This stage:** `CURSOR_PR004_TASK.md` and `spec/docs/08_pr004/**` with the V4 candidate at `spec/db/migration-candidate/V4__loyalty_engine.sql`.
4. Completed PR-001/002/003 and their immutable V1/V2/V3 Flyway migrations.

## Rules
- PR-004 is **DDL and database integration only**, not the Loyalty Java business engine.
- New production Flyway migration: **V4 only**; copy the reviewed candidate unchanged. DO NOT edit V1/V2/V3, V2 entities, V3 outbox, Bootstrap, login or dispatch.
- Seven domain tables, and only seven: `program_version`, `account`, `operation`, `points_lot`, `stamp_cycle`, `reward`, `ledger_entry`.
- Infrastructure Outbox already exists in V3; **do not recreate, modify or direct-update** it.
- Keep original ERD-02 v1.0 ledger triggers, immutable history, operation guards; plus five specific FKs to V2 data. Change baseline design only with a specific reproducible defect and architect approval.
- Use PostgreSQL 17, Flyway, Spring JDBC, Testcontainers, JUnit, ArchUnit, Java 21 and existing Gradle; **no H2, ORM or extra database**.
- Tenant isolation: `(organization_id, membership_id)` and `(organization_id, location_id)` must be verified by real FK violations; SQL roles/asset-domain checks not invented silently.
- Add **no** Loyalty REST API, rewards business service, wallet, billing, outbox transport or automatic event publishing in this PR.
- Run `./gradlew clean test bootJar` on real PostgreSQL17 Testcontainers and report actual test count and Flyway V1-V4.
- When in doubt about actual source compatibility, report exact lines with proposed minimal remedy; do not silently change contracts.
