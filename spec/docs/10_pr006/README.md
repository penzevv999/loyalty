# PR-006-A — Architecture Contracts and Security Boundary

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

Правки PR-006-A.R1 закрывают замечания ревью F01–F07 внутри этого каталога. Пакет по-прежнему не утверждён и не разрешает реализацию.

Этот каталог — предлагаемый handoff для прикладного Loyalty API. Он не разрешает писать контроллеры, миграции или менять PR-005.

## Назначение

Зафиксировать принятые архитектурные решения D-01 и D-03–D-07, оставить D-02 открытым и описать границу доверия между уже принятым Headless Loyalty Core и будущим HTTP.

## Master-система и владельцы

| Роль | Система | Что уже принадлежит ей | Что этот draft не передаёт |
| --- | --- | --- | --- |
| Master финансовых эффектов | PR-005 `LoyaltyCommandService` | `recordPointsPurchase`, `recordStampPurchase`, `redeemRewards`, `getAccountState`, ledger, operation, outbox | Новый HTTP и новая схема |
| Master staff identity | PR-002 `StaffIdentityService` | Opaque bearer, `StaffPrincipal`, session revocation, TOTP admin grant | Loyalty-полномочия |
| Membership lookup | `JdbcMembershipReader` | Чтение `(organization_id, membership_id)` и state | Доказательство предъявления карты |
| Credential provider | Не выбран | Нет production validator | Wallet, SMS, выпуск карт |
| POS / payment | Не выбран | Нет | Подтверждённая оплата |
| Вызывающий канал | Будущее приложение бариста | Нет Loyalty route | Не является источником `staffUserId` |

Секреты staff-сессии и TOTP остаются в контуре PR-002. Вызывающая система не передаёт credential signing keys. Точный протокол credential — открытый ADR, не этот пакет.

## Зависимости

Приняты PR-001–PR-005. PR-006-D0: `INVENTORY COMPLETE — ACCEPTED BY ARCHITECT`. Исторический API-01 остаётся проектом и в этом каталоге не переписывается.

## Состав

| Файл | Содержание |
| --- | --- |
| `00_SCOPE_AND_DECISIONS.md` | D-01–D-07, исключения, матрица доказательств |
| `01_AUTHENTICATION_AND_MEMBER_TRUST.md` | Последовательности доверия и threat model |
| `02_HTTP_CONTRACT_PROPOSAL.md` | Семь исторических операций и readiness |
| `03_ERRORS_AND_IDEMPOTENCY.md` | `ErrorBody`, replay, request-status |
| `04_ACCEPTANCE_MATRIX.md` | Будущие проверки, ещё не существующие |
| `05_IMPLEMENTATION_GATES.md` | Условия PR-006-B/C/D и STOP |
| `06_OPEN_DECISIONS_AND_TRACEABILITY.md` | Открытые вопросы и расхождения |
| `api-pr006-draft.yaml` | DRAFT OpenAPI, не контракт реализации |

## Инженерные ограничения, которые сохраняются

Из действующего `spec/AGENTS.md` сохраняются: Java 21, Spring JDBC, PostgreSQL 17, Flyway без правки V1–V4, семь таблиц Loyalty, один Outbox PR-003, запрет H2 и JPA, tenant FK, запрет прямого изменения Outbox. Устаревшая фраза «активный PR-004» и приоритет API-01 над принятым PR-005 не применяются. Предлагаемая правка AGENTS описана в `06_OPEN_DECISIONS_AND_TRACEABILITY.md` и в сам AGENTS не внесена.

## Публичный контракт сейчас

Публичный Loyalty HTTP отсутствует. Этот пакет предлагает будущее изменение публичного контракта и одновременно фиксирует, что внутренняя доработка PR-005 этим draft не разрешена. Пока документы не утверждены, **изменения публичного API не разрешены**.
