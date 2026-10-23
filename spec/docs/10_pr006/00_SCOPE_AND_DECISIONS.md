# 00 — Scope and decisions

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

## Scope этого пакета

Входит: архитектурный контракт границы staff identity, credential presentation, member context, HTTP-ошибок и соответствия одной внутренней команде PR-005.

Не входит и этим документом не разрешается: код, тесты, V5, контроллеры, Wallet issuance, SMS, Billing, POS adapter, CANCEL, debt, смена режима программы.

## Матрица доказательств

| ID | Решение или правило | Источник доказательства | Статус знания | Владелец следующего действия |
| --- | --- | --- | --- | --- |
| DEC-001 | Opaque bearer и `StaffPrincipal(staffUserId, sessionId)` уже проверяются по hash сессии | `BearerAuthenticationFilter`, `StaffIdentityService.requireBearer` | Подтверждено | Не менять модель без нового ADR |
| DEC-002 | `staffUserId` команды — lookup, не proof аутентификации | `LoyaltyCommandService` javadoc | Подтверждено | Будущий HTTP обязан брать principal |
| DEC-003 | Membership UUID не доказывает предъявление карты | PR-006-D0; `JdbcMembershipReader` только lookup | Подтверждено | Архитектор credential ADR |
| DEC-004 | Credential validator и member context в коде отсутствуют | PR-006-D0 inventory | Подтверждено | PR-006-B только после приёмки A |
| DEC-005 | POS confirmation отсутствует | API-01 §1 называет ручной ввод риском; кода POS нет | Подтверждено | Product owner D-02 |
| DEC-006 | Один HTTP не вызывает несколько финансовых команд | Решение D-03 этого пакета; команды PR-005 раздельны | Целевое решение | Архитектор при приёмке A |
| DEC-007 | Persisted balance не является spendable points | `JdbcAccountStateReader` SELECT; READ-08 | Подтверждено | Не переименовывать поле |
| DEC-008 | `LoyaltyFailure` не обработан `ApiExceptionHandler` | `ApiExceptionHandler` ловит `DomainFailure` | Подтверждено | Контракт маппинга до кода |
| DEC-009 | V5 не создаётся этим пакетом | Flyway V1–V4; решение D-07 | Подтверждено | Отдельное разрешение на схему |
| DEC-010 | TTL, storage context и crypto protocol не заданы | Утверждённого ADR нет | Открытый вопрос | Архитектор, отдельный ADR |

## D-01 — Membership trust

**ADOPTED в этом draft. Не является разрешением на код.**

UUID Membership не даёт бариста доступ к финансовому или read endpoint. Нужна отдельная trusted presentation boundary: provider-agnostic проверка credential и short-lived member context.

Обязательные свойства, без чисел TTL и без выбора хранилища:

- привязка к organization;
- привязка к location;
- привязка к аутентифицированным staff и session;
- привязка к membership;
- истечение срока;
- модель угрозы replay;
- поведение revocation;
- credential material не попадает в логи и ответы;
- отказ при неактивных membership, customer, staff, role или assignment;
- запрет cross-tenant reuse.

Три проверки обязательны и не заменяют друг друга:

1. Credential proof — карта или иной provider credential действительно предъявлен.
2. Staff authentication — `StaffPrincipal` из bearer.
3. Authorization — BARISTA, assignment, organization и location допускают конкретную операцию.

## D-02 — Purchase trust

**PRODUCT DECISION OPEN. Вариант не выбран.**

| Вариант | Смысл | Что уже есть в коде | Production purchase HTTP |
| --- | --- | --- | --- |
| A | Бариста вводит уже оплаченную покупку | Поля `grossKopeks` и `paidCoffeeUnits` принимает внутренняя команда от вызывающего процесса. Проверки оплаты нет | Не разрешён, пока продукт явно не примет A и не будут описаны риски ниже |
| B | Сервер проверяет покупку у доверенного POS | Нет POS identity, sale id, paid state, receipt dedup | Не разрешён, пока нет источника и контракта |
| C | Отложить финансовый HTTP до появления доверенного источника | Совпадает с текущим фактом | Purchase write не входит в ближайший срез |

Ручной ввод не является подтверждением POS.

Если позже будет принят A, до кода отдельно документировать, не утверждая что это уже реализовано:

- кто вводит сумму;
- операционный риск ложной оплаты;
- минимальный audit trail;
- как исправляется ошибочная покупка, учитывая что CANCEL в PR-005 нет;
- кассовые ограничения;
- защита от повторной регистрации одного чека. Текущий idempotency key выбирает вызывающий и не равен идентификатору чека.

Если позже будет принят B, потребуются: trusted POS identity, sale identity, подтверждённый paid state, дедупликация одного реального чека, порядок повторов, подлинность источника, сверка.

До решения D-02 production purchase write endpoint не разрешён.

## D-03 — Purchase shape

**ADOPTED.**

Запрещён один внешний purchase endpoint, который сам вызывает несколько финансовых команд. Будущая HTTP write-операция соответствует ровно одной команде:

- POINTS purchase → `LoyaltyCommandService.recordPointsPurchase`;
- STAMPS purchase → `LoyaltyCommandService.recordStampPurchase`;
- REWARD_ONLY → `LoyaltyCommandService.redeemRewards`.

Смешанная транзакция, совместный purchase-and-reward orchestration и переключение режима программы не входят в минимальный контракт.

## D-04 — Read semantics

**ADOPTED.**

`getAccountState` возвращает сохранённые `accountId`, `balance`, `version`. Это не spendable points. Запрещено называть persisted balance `pointsAvailable`, исполнять EXPIRE из HTTP read и менять record `AccountState` ради API-01.

В спецификации разделены два контракта:

| Контракт | Состояние |
| --- | --- |
| Internal persisted account state | Реализован PR-005 |
| Authoritative spendable balance | Не реализован и этим пакетом не задаётся |

## D-05 — Scope exclusions

**ADOPTED.** Не включать автоматически: CANCEL и compensation, refund, debt, Billing, public Wallet, выпуск реальных Wallet credential, SMS, program switching, analytics, program publishing.

Абстракция проверки credential допустима как контракт PR-006. Это не разрешение писать Wallet-интеграцию.

## D-06 — HTTP errors

**ADOPTED.**

Единственная структура ответа об ошибке: `ErrorBody(code, message, traceId)` из `ApiExceptionHandler`. Не каждый `LoyaltyFailure` становится HTTP 500. Отдельные server-owned коды в `03_ERRORS_AND_IDEMPOTENCY.md` намеренно становятся 500 `INTERNAL_ERROR` с редактированным текстом. Клиентский бизнес-отказ остаётся 422. Внутренние SQLSTATE, секреты, чужие UUID, balance и response snapshot в публичное сообщение не входят.

429 и rate limiter не обещаются: механизма в приложении нет.

Таблица кодов — в `03_ERRORS_AND_IDEMPOTENCY.md`.

## D-07 — Persistence

**ADOPTED.** V5 сейчас не создавать. Анализ состояния — в `06_OPEN_DECISIONS_AND_TRACEABILITY.md`. Новая таблица не объявляется обязательной без отдельного доказательства и разрешения.

## Архитектурные инварианты

| Область | Правило |
| --- | --- |
| Владение | Финальный финансовый статус принадлежит транзакции PR-005. HTTP не создаёт operation, ledger и outbox. |
| Данные | `staffUserId` берётся из `StaffPrincipal`. Membership для финансового доступа берётся только из проверенного context. Gross и coffee units, если когда-либо появятся, остаются данными вызывающего и не становятся доказательством оплаты. |
| Статусы | `PENDING`, `COMPLETED`, `FAILED` уже есть у `loyalty.operation`. Публичные `IN_PROGRESS` и `NOT_FOUND` request-status не утверждены. |
| Асинхронность | Outbox не доставляет событие внутри команды. HTTP не добавляет callback Wallet или POS. |
| Безопасность | Bearer opaque. Admin grant не заменяется ролью ADMIN. Context не даёт права на покупку. |
| Деньги | Cashback и FEFO считает только PR-005. Источник суммы до D-02 не доверенный. |
