# PR-003 — Transactional Outbox handoff v1.0

**Статус:** ARCHITECTURAL DESIGN READY FOR IMPLEMENTATION, **not** code/tests completed. **Дата:** 21 октября 2026 г.

Иерархия документов PR-003:

1. `spec/docs/07_pr003/docs/00_SCOPE_DECISIONS.md` — scope и утверждённые инженерные решения.
2. `spec/db/migration-candidate/V3__infrastructure_outbox.sql` — проект V3, скопировать в runtime Flyway после принятия задания Cursor.
3. `spec/docs/07_pr003/docs/01_EVENT_MODEL.md` — OutboxWriter / message / producer idempotency.
4. `spec/docs/07_pr003/docs/02_CLAIM_RETRY_FENCING.md` — SQL, leases, delivery lifecycle.
5. `spec/docs/07_pr003/docs/03_WORKER_ARCHITECTURE.md` — runtime, transactions, scheduling.
6. `spec/docs/07_pr003/docs/04_OPERATIONS.md` — runbook и будущие операционные gates.
7. `spec/docs/07_pr003/docs/05_ACCEPTANCE.md` — OBX-01…32 обязательные проверки.
8. `spec/docs/07_pr003/docs/06_IMPLEMENTATION_PLAN.md` — этапы 003-A…003-D.
9. `spec/docs/07_pr003/contracts/outbox-event-envelope-v1.schema.json` — schema внутреннего message.
10. `spec/docs/07_pr003/diagrams/*.mmd` — state / sequence.
11. `spec/docs/07_pr003/docs/CODEX_REVIEW_PR003.md` — независимый READ-ONLY review после реализации.
12. Корневые `CURSOR_PR003_TASK.md`, `README_PR003.md`, обновлённый `spec/AGENTS.md`.

Предшествующие источники в уже существующем репозитории: `spec/docs/adr/ADR-0002-database-and-outbox-ownership.md`, ERD-02 v1.0, ARCH-03, `spec/docs/06_pr002/` и утверждённые бизнес-правила. Пакет **накладывается** на существующий репозиторий, не заменяет `src` или старую документацию.

**Внимание:** этот архив — спецификация и SQL-кандидат, а не готовая реализация. В данной среде нет актуального checkout PR-002 и PostgreSQL 17 с Docker; реальная V3 migration/Java/worker проверки должны быть выполнены Cursor на локальной машине. Не объявлять их выполненными.
