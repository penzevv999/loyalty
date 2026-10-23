# ERD PR-002 — проект структуры данных

**Канонический кандидат DDL:** `spec/db/migration-candidate/V2__identity_organizations_customers.sql`. Этот документ поясняет контракт миграции; не переносить DDL обратно из диаграммы.

## Владение таблицами

| Схема | Таблицы | Ответственный модуль |
|---|---|---|
| `identity` | `staff_user`, `staff_session`, `mfa_totp`, `admin_grant`, `platform_role` | Staff Identity + Authentication |
| `organizations` | `organization`, `location`, `staff_role`, `location_assignment`, `invitation` | Organizations |
| `customers` | `customer`, `membership` | Customers |
| `infrastructure` | `audit_event` | Audit infrastructure |

Итого **13 новых таблиц**, все в **одной V2 migration**, не заменяющей V1. Не создавать дополнительные `loyalty.order`, `customer_profile`, `wallet_pass`, `billing_subscription`, `outbox_event` в PR-002.

## Основные связи и ключи

- `identity.staff_user.id` — внутренний UUID сотрудника; **не глобальный Customer ID**.
- `identity.staff_session` и `identity.admin_grant` хранят исключительно **SHA-256** от криптографически случайных 256-битных токенов; оригиналы выдаются ровно один раз.
- `identity.mfa_totp` содержит encrypted secret и monotonic `last_accepted_step`; TOTP seed не логировать.
- `organizations.organization.id` — единый tenant scope; **ИНН не уникален**, индексирован только для поиска.
- `organizations.staff_role` PK `(organization_id,staff_user_id,role)`; ADMIN/BARISTA можно иметь одновременно. При повторном разрешённом назначении REVOKED row может снова стать ACTIVE с обязательным аудитом. Отдельной истории действий в самой таблице не требуется — append-only audit.
- `organizations.location` содержит `(organization_id,id)` UNIQUE; все tenant-scoped назначения и приглашения ссылаются по обеим колонкам.
- `organizations.location_assignment` требует роль BARISTA по составному FK. Статусы role и location дополнительно проверяются сервисом: FK защищает *существование*, но не статус.
- `organizations.invitation` имеет token hash, роль и при BARISTA — ровно одну Location; автоматическое истечение **вычисляется через `expires_at`**, отдельная задача изменения статуса не нужна.
- `customers.customer` — глобальная identity, уникальность по keyed HMAC нормализованного подтверждённого E.164. Телефон шифруется AES-GCM. Для анонимизированного Customer lookup/ciphertext NULL; записи FK Membership/ledger остаются.
- `customers.membership` — один membership на `(organization_id,customer_id)`, глобальный клиент может иметь разные memberships в двух независимых арендаторах.
- `infrastructure.audit_event` — append-only. Для `adminGrant` и auth/login доступов аудит не содержит raw-токенов/секретов, даже внутри `metadata`.

## Жизненные циклы

`Organization`: SUBMITTED → APPROVED или REJECTED; APPROVED → SUSPENDED; SUSPENDED → APPROVED решением Platform Admin. Поле `approved_at` записывается только при первом одобрении и затем неизменно; повторы не перезапускают TRIAL. REJECTED → APPROVED запрещено в PR-002 (новая заявка отдельной организацией).

`Location`: NEW → ARCHIVED → NEW; ACTIVE → ARCHIVED → NEW; переход NEW→ACTIVE **недоступен через PR-002** и будет выполнен только подтверждённым Billing-процессом с проверкой оплаты. Архивация не удаляет операции и не переактивирует назначений после восстановления.

`StaffRole`: ACTIVE → REVOKED, с возможным восстановлением ACTIVE по новой явной админской команде и с аудитом. При отзыве BARISTA её активные location assignments деактивируются.

`Membership`: ACTIVE ↔ FROZEN, но переход в FROZEN/обратно в PR-002 **не публикуется через HTTP**: внешняя проверка личности и legal gates не завершены. Frozen Membership не может инициировать новые loyalty операции, но Ledger сохраняется.

`Invitation`: PENDING → ACCEPTED либо REVOKED; по истечении `expires_at` PENDING приглашение считается недействительным, даже если статус ещё PENDING.

## Миграция и правила PostgreSQL

- `gen_random_uuid()` — встроенная функция PostgreSQL 17; `uuid` идентификаторы.
- `timestamptz` хранит моменты во времени, серверная политика — UTC, business timezone проверяется через `ZoneId.of` без вызова PostgreSQL `SET TIMEZONE` на каждом tenant запросе.
- Не делать `UNIQUE(inn)`. При одинаковом ИНН у двух организаций данные разграничивает **UUID организации**.
- Точные границы идентификаторов, username и строк заданы в SQL. Принимать `inn` только после проверки контрольных цифр по РФ в Java; БД проверяет лишь 10/12 цифр.
- Отсутствует `ON DELETE CASCADE` для истории и ПДн: soft transitions и legal deletion требуют явной стратегии; никакие доменные записи не стираются каскадно.
- Для любого списка по организации обязателен WHERE `organization_id=:trustedOrgId`, где trustedOrgId проверен сервисом по session+role/grant; UUID из HTTP-пути сам по себе не даёт прав.
- Права PostgreSQL пользователя приложения ограничить штатным принципом least privilege перед staging: отдельная migration-роль vs runtime-role — следующая эксплуатационная работа. При использовании одной роли trigger `audit_event` защищает от случайного UPDATE/DELETE, но **не** от собственника таблиц или superuser.
- Не использовать JPA automatic DDL; только Flyway и Spring JDBC (`JdbcClient`/`NamedParameterJdbcTemplate`).

## Связь с ERD-02 Loyalty

Существующая Loyalty схема v1.0: `account.membership_id`, `operation.membership_id`, `operation.location_id`, `operation.actor_user_id`, все UUID. Для будущей миграции:

- `(operation.organization_id, operation.membership_id)` → `customers.membership(organization_id,id)`;
- `(account.organization_id,account.membership_id)` → `customers.membership(organization_id,id)`;
- `(operation.organization_id,operation.location_id)` → `organizations.location(organization_id,id)` (location nullable для системного expiry);
- `operation.actor_user_id` → `identity.staff_user(id)` если non-null;
- `program_version.organization_id` → `organizations.organization(id)`;
- полный набор FK определяется поздней **Loyalty** миграцией с сохранением 7 таблиц и проверкой конкурентных транзакций.

Не вставлять эти FK в V2 (таблицы `loyalty.*` ещё не существуют). Не активировать Loyalty DDL в PR-002.

## Что проверяет база, а что только приложение

| Проверка | Где |
|---|---|
| FK tenant в location assignment и invite, membership уникальность, индекс phone, append-only audit | PostgreSQL |
| Истинное состояние роли, MFA grant, срок действия приглашения, одобрение организации, запрет последнего Admin | Java service в транзакции |
| INN checksum, IANA timezone, username canonicalization, password policy | Java validation + SQL защитные CHECK |
| Первичная проверка оплаты точки, GRACE, trial, реальный статус покупки | Не реализуется в PR-002; Billing/Loyalty позже |
| SMS OTP и право создать Customer, восстановить phone | Не реализуется до SMS integration; нет публичного bypass |
