# ADR-0002 — Схемы БД, порядок Flyway, владелец Outbox

**Статус:** ACCEPTED for engineering bootstrap, 2026-10-20.

## Что утверждено

ARCH-02: одна PostgreSQL, доменное владение таблицами, append-only Loyalty Ledger, Transactional Outbox. ERD-02 v1.0 — семь таблиц Loyalty + одна общая инфраструктурная `infrastructure.outbox_event`.

## Решение по ответственности

- `infrastructure` — **единственный владелец** `infrastructure.outbox_event`, ее миграций, retry scheduler и дедупликации доставки; домены публикуют event через внутренний контракт OutboxWriter в **той же** JDBC transaction, что и business ledger.
- Customers владеет Customer/Membership/PII, Organizations — Organization/Location, Loyalty — семью своими таблицами. Чужие таблицы не UPDATE/DELETE напрямую.
- Общая БД и FK между доменами допустимы, если связи имеют точные tenant-key составные ограничения и migration ownership; запрещены внешние side effects внутри бизнес-транзакции.

## Миграционная политика

**PR-1:** `src/main/resources/db/migration/V1__bootstrap.sql`:

```sql
CREATE SCHEMA IF NOT EXISTS infrastructure;
```

Никаких loyalty/account/ledger/reward или Wallet таблиц в V1; никаких пустых V1. Flyway history хранится в стандартной области конфигурации приложения, используется одна линейная история версий. Нельзя повторно создавать миграцию с V1.

**PR-2+:** проектировать и применять схемы и таблицы по зависимостям; НЕ закреплять несуществующие V2/V3/V4 имена до готовности конкретных доменных ERD. Рекомендуемый логический порядок: доменные Identity/Organizations/Customers/Membership → инфраструктурный Outbox (до первой доменной публикации) → Loyalty таблицы и FK. Разделить кандидат `db/migration-candidate/V1__init_loyalty_schema.sql`: часть `infrastructure.outbox_event` переходит во владеющую infrastructure-миграцию, Loyalty-только DDL — в более позднюю миграцию с новой версией. Не переименовывать и не редактировать уже примененные Flyway миграции.

Существующий **кандидат** `db/migration-candidate/V1__init_loyalty_schema.sql` не выполнять и не помещать на classpath `db/migration`; он не запускался через Flyway. Исходный v0.3 SQL прошел psql-тесты, что не равно production review.

## Проверка

- `flyway_schema_history`: V1 SUCCESS один раз, повтор startup — без новых записей.
- Flyway использует реальную PostgreSQL в Testcontainers, не H2.
- Если DB не отвечает: readiness DOWN; никаких фальшивых «UP».
- После добавления core-таблиц тестировать cross-tenant FK/locking, неизменяемость ledger и согласованность Outbox.
