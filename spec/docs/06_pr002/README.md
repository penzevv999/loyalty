# PR-002 — Identity, Organizations, Customers · авторский дизайн v1.0

**Назначение:** передать готовое архитектурное задание в Cursor Agent. **Cursor реализует код; Codex выполняет независимое ревью.** Проектирование и изменение продуктовых правил — не задача Cursor.

Дата: 20.10.2026. Статус: **implementation specification** для PR-002. Это новый пакет проектных решений, не утверждение, что все детали присутствовали в пользовательском ТЗ.

## Как применять

1. Оставьте текущую кодовую базу PR-001 (30 успешных тестов, Boot 4.1.1) без перезаписи. **Не распаковывайте поверх `src/` чужой проект** — в архиве только документы и кандидаты миграций.
2. Скопируйте `spec/docs/06_pr002/` из этого пакета в соответствующий каталог репозитория (или оставьте в корне вместе с `CURSOR_PR002_TASK.md`, скорректировав пути).
3. Перенесите `spec/db/migration-candidate/V2__identity_organizations_customers.sql` как входной кандидат; **именно Cursor** интегрирует его в `src/main/resources/db/migration/V2__identity_organizations_customers.sql` и проверяет через Flyway в PostgreSQL 17.
4. Сообщение агенту — `CURSOR_PR002_TASK.md`. Для второго этапа контроля — `docs/CODEX_REVIEW_PR002.md`.
5. При расхождении с более ранними техническими черновиками этот пакет приоритетен **только для PR-002**. Утвержденное ТЗ v0.10 и принятые решения продукта — выше этого технического проекта.

## Важнейшие границы

- `staff_user` — **сотрудник SaaS** (админ/бариста), `customer` — **покупатель кофейни**. Это разные идентичности; клиентский телефон не является login сотрудника.
- Customer глобален, `membership` принадлежит одной Organization. Membership создается только после **реальной успешной SMS OTP в следующем этапе**; никакой REST endpoint «создай verified клиента» в PR-002 не публикуется.
- Organization после одобрения еще не получает автоматического права проводить покупки: доступность зависит от Billing/Location activation, которые будут позже. `location=NEW` **не равняется ACTIVE**.
- MFA для админских действий: TOTP + краткоживущий отдельный `adminGrant` привязанный к сессии и scope; бариста не получает admin-права по одному login.
- Wallet, loyalty operation/ledger, Subscription, Outbox table, SMS delivery не входят в PR-002.

## Файлы

- `CURSOR_PR002_TASK.md` — непротиворечивое задание на реализацию.
- `docs/00_SCOPE_AND_DECISIONS.md` — решения, границы, принятые допущения.
- `docs/01_DOMAIN_ERD.md` — таблицы, связи, инварианты, индексы.
- `docs/02_SECURITY.md` — staff auth, TOTP step-up, tenant RBAC, privacy.
- `docs/03_TRANSACTIONS.md` — атомарность, гонки, приглашения, жизненные циклы.
- `docs/04_API.md` + `contracts/pr002-openapi.yaml` — HTTP-поверхность PR-002.
- `docs/05_ACCEPTANCE_TESTS.md` — точная матрица позитивных/негативных тестов.
- `docs/06_INTEGRATION_AND_GATES.md` — связь с ERD-02/API-01, то, что **пока не реализовать**.
- `docs/CODEX_REVIEW_PR002.md` — отдельное задание ревьюеру.
- `spec/db/migration-candidate/V2__identity_organizations_customers.sql` — детерминированная схема после V1 (не проверена Flyway).
- `diagrams/erd-pr002.mmd` — схема связей.
- `checks/check_package.py` — статическая проверка документов/SQL-кандидата.

**Статус проверок:** SQL-кандидат не объявлен выполненным на реальном PostgreSQL. Cursor обязан выполнить Flyway и Testcontainers. В пакете нет приложения, production-секретов или выдуманных результатов тестов.
