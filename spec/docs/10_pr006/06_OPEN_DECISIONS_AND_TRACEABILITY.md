# 06 — Open decisions and traceability

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

## Источники

| Источник | Как использован | Как не использован |
| --- | --- | --- |
| `spec/AGENTS.md` | Java 21, JDBC, PostgreSQL 17, Flyway, семь таблиц, один Outbox, запрет H2 и JPA | Фраза про активный PR-004 и приоритет API-01 над PR-005 |
| `spec/docs/05_handoff/STATUS_AND_PRIORITIES.md` | Статусы PR-001–PR-004 | Не как разрешение PR-006 |
| `DECISIONS_ADOPTED.md` | ARCH-01 monolith, Wallet не в текущем bootstrap | REL-01 не превращает draft в публичный API |
| ADR-0001, ADR-0002 | Стек и границы bootstrap | Не задают TTL credential |
| PR-002 `02_SECURITY.md` | Opaque session, MFA admin, 401 и 403 | Не заменяется JWT |
| PR-005 handoff v2.0 и gates | Три команды, persisted read, исключения | Не расширяется этим пакетом |
| PR-006-D0 | Принятый inventory | Не является приёмкой API |
| `API_01_Contract_v0_1.md` и `api-01-loyalty-openapi.yaml` | Сверка семи путей | Файлы не редактировались и не утверждены |
| TZ v0.10 | Бизнес-контекст MVP | Не закрывает D-02 |

## Противоречия

| ID | Факт | Следствие для handoff |
| --- | --- | --- |
| C-01 | AGENTS называет активным PR-004 и ставит API-01 выше более позднего ядра | Нужна отдельная правка AGENTS. В этом пакете файл не менялся |
| C-02 | API-01 описывает ручной ввод суммы как рабочий риск, код оплаты не проверяет | Это не выбор варианта A |
| C-03 | API-01 `purchases` совмещает начисление и списание | D-03 запрещает такой HTTP |
| C-04 | API-01 требует `pointsAvailable` | D-04 запрещает подменять им persisted balance |
| C-05 | API-01 включает 429 `RATE_LIMITED` | Механизма нет, 429 не обещается |
| C-06 | `loyalty.operation.kind` допускает `CANCEL` | Executor отсутствует |
| C-07 | API-01 request-status обещает `IN_PROGRESS` и `NOT_FOUND` | Сервиса нет; `NOT_FOUND` не доказывает отсутствие первой попытки |
| C-08 | `ApiExceptionHandler` не знает `LoyaltyFailure` | Немапленный отказ сегодня попадает в общий 500. Draft после F06 различает намеренный 500 `INTERNAL_ERROR` для server-owned кодов и 422 для клиентского отказа. Handler не изменён |

## Предлагаемое обновление AGENTS

Отдельным заданием архитектора, не этим PR:

- заменить активный этап с PR-004 на фактически принятый контур PR-001–PR-005;
- убрать автоматическое утверждение API-01;
- сохранить инженерные запреты: Java 21, JDBC, PostgreSQL 17, неизменные V1–V4, семь таблиц Loyalty, один Outbox, запрет H2 и JPA, tenant FK;
- указать, что PR-006-A является draft и не разрешает Loyalty HTTP.

## Persistence analysis

V5 не создаётся. Новая таблица не объявлена обязательной.

| Состояние | Нужно хранить | Можно вычислить | Варианты | Риск | Уже есть | Новая таблица |
| --- | --- | --- | --- | --- | --- | --- |
| Credential verification | Одноразовый challenge, если реализуется принятый протокол C. Сам proof в лог и в ответ не кладётся | Результат проверки на один запрос | Серверный журнал challenge. Production verifier отсутствует | Stateless зависит от гарантий provider, которых нет | Нет verifier | Кандидат описан R-10. Таблица не создана. V5 не разрешена |
| Member context | Stateful hash, связи org, location, staff, session, membership, credential, epoch, срок, revoked | Подписанный token не выбран | Архитектурно выбрана opaque модель A | Replay и отзыв между выдачей и командой | Нет | Не создана. V5 не разрешена |
| Revocation session | Уже хранится `revoked_at` | Нет | Текущая opaque session | Checkpoint видит отзыв, уже записанный до проверки. Отзыв после checkpoint не сериализован с финансовой транзакцией: PR-005 не блокирует `identity.staff_session` | `identity.staff_session` | Нет |
| Revocation credential и context | `revoked_at` и сравнение epoch модели A | Нельзя вывести отзыв, если строки ещё нет | Строка credential и строка context | В коде отзыва нет, пока таблицы не созданы | Нет | Архитектура принята. Таблица не создана |
| Audit | Действие, actor из principal, org, результат без секретов | Нет | Расширение allowlist `JdbcAuditWriter` | Неизвестное action сегодня бросает `IllegalArgumentException` | `infrastructure.audit_event` для identity и org | Не обязательна, если хватит существующей таблицы и нового allowlist |
| POS identity и paid state | Только для варианта B | Не выводится из суммы бариста | Внешний источник плюс локальная ссылка | Вариант A не создаёт подлинность POS | Нет | Не обязательна, пока D-02 открыт |
| Receipt dedup | Идентификатор реального чека, если продукт его введёт | Idempotency-Key вызывающего чеком не является | Отдельный уникальный ключ источника | Повтор чека другим ключом создаст вторую operation | Уникальность только scope плюс idempotency key | Не доказана до D-02 |
| HTTP request-status | Отдельное тело ответа, если byte-for-byte гарантия потребует хранить HTTP | Статус `loyalty.operation` отвечает не на все обрывы до insert | Не строить сервис в этом пакете | `NOT_FOUND` слабый | Operation и idempotency snapshot команды | Не обязательна |

Существующие таблицы, которые будущий срез может читать, не меняя их контракт: `staff_session`, membership и customer, `loyalty.account`, `loyalty.operation`, idempotency snapshot, ledger. Чтение не превращает lookup membership в proof.

## Open issues

### ARCHITECT DECISION REQUIRED

| ID | Вопрос |
| --- | --- |
| R-10 | Архитектура ACCEPTED WITH CONDITIONS после R10.R2: `spec/docs/10_pr006/ADR_R10_CREDENTIAL_MEMBER_CONTEXT.md`. Production и implementation dependencies остаются OPEN: holder channel, числа TTL, остаточный риск Policy A для production, V5, operational endpoints, PR-006-B. C — условная цель, production fail-closed. Policy B не принята. Реализация без отдельного разрешения запрещена |
| R-11 | Точный public JSON успеха и граница replay относительно `traceId` |
| R-12 | Нужен ли GET operation в минимальном срезе и кто его читает |
| R-13 | Входит ли reward redemption в первый operational срез после credential, отдельно от D-02 |
| R-14 | Расширение audit allowlist под loyalty actions |
| R-15 | Правка `spec/AGENTS.md` |

### PRODUCT OWNER DECISION REQUIRED

| ID | Вопрос |
| --- | --- |
| D-02 | Вариант A, B или C для purchase trust. Не выбран |
| D-02-A | Если A: кто вводит сумму, риск, audit, исправление ошибки при отсутствии CANCEL, кассовые ограничения, повтор чека |
| D-02-B | Если B: POS identity, sale identity, paid state, dedup, повторы, подлинность, сверка |

### DEPENDENCY NOT IMPLEMENTED

| ID | Зависимость |
| --- | --- |
| DEP-01 | Production credential verifier |
| DEP-02 | Short-lived member context |
| DEP-03 | Trusted POS или payment confirmation |
| DEP-04 | HTTP-маппинг `LoyaltyFailure` |
| DEP-05 | CANCEL executor |
| DEP-06 | Authoritative spendable balance |
| DEP-07 | Request-status service |
| DEP-08 | Публичные Loyalty routes |
| DEP-09 | Wallet issuance, SMS, Billing, program publishing |

## Trace текущего кода

| Утверждение draft | Подтверждение |
| --- | --- |
| Bearer opaque | `OpaqueTokens`, `BearerAuthenticationFilter` |
| Principal не из JSON | `StaffPrincipal` создаётся фильтром |
| Admin MFA не обходится ролью | `requireOrganizationGrant` |
| Три команды и read | `LoyaltyCommandService` |
| Facade без class-level transaction | `JdbcLoyaltyCommandService` |
| Hash включает staffUserId и не включает context token | `CanonicalRequestHasher` |
| Eligibility не читает staff_session | `JdbcLoyaltyEligibilityReader.assertEligible` блокирует organization, location, membership, customer, staff, роль и assignment |
| Error body | `ErrorBody(code, message, traceId)` |
| 503 на `DataAccessException` | `ApiExceptionHandler` |
| 429 отсутствует | В handler нет ветки 429 |
| V5 отсутствует | Миграции V1–V4 |
