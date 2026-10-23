# Статус и приоритеты документов — актуальная редакция handoff v2

| Порядок | Документ | Статус |
|---|---|---|
| 1 | ТЗ v0.10 в `docs/01_requirements/*.md` | Согласованные бизнес-правила MVP |
| 2 | `docs/05_handoff/DECISIONS_ADOPTED.md` | Подтвержденные поздние решения пользователей |
| 3 | `docs/adr/ADR-0001-bootstrap-stack.md`, `ADR-0002-database-and-outbox-ownership.md` | Принятые инженерные решения для начала реализации |
| 4 | `docs/05_handoff/RESOLVED_ITEMS_AND_GATES.md` | Закрытые технические вопросы и внешние ограничения |
| 5 | `docs/03_loyalty_database/ERD_02_Loyalty_Engine_v1_0_baseline.md` | Базовая проектная ERD Loyalty (семь таблиц), не production SQL |
| 6 | `docs/02_architecture/ARCH_03_Loyalty_Transactions_v0_1.md` | Предложение по алгоритмам, не production |
| 7 | `docs/04_api` | API-01 v0.1 проект, не реализованное API |
| 8 | `docs/02_architecture/MVP_Loyalty_Architecture_Proposal_v0_1_2026-10-20.md` | Проект архитектуры с подтвержденными ARCH-01/02; неприоритетен перед актуальными ADR |
| 9 | `db/migration-candidate/V1__init_loyalty_schema.sql`, `tests/postgresql/` | Архив тестируемой v0.3 SQL DDL и тестовых процедур, НЕ Flyway production миграция |

**ТЗ v0.10 не переписывается заново** из-за выбора Java 21/Gradle: это технологический ADR, а не новая бизнес-функция. Старая Word-редакция v0.10 намеренно исключена из канонического Coding Pack во избежание расхождения версий с Markdown. AGENTS and PR-001 rules are the current work instructions.
