# 01 — Authentication and member trust

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

## Реестр уже существующих методов

| Полное имя | Протокол | Вызывающая сторона | Назначение | Следующий эффект | Раздел |
| --- | --- | --- | --- | --- | --- |
| `StaffIdentityService.requireBearer` | Java, JDBC | `BearerAuthenticationFilter` | Найти живую сессию по SHA-256 токена | `StaffPrincipal` в SecurityContext | A |
| `StaffIdentityService.requireOrganizationGrant` | Java, JDBC | Admin HTTP PR-002 | Проверить TOTP grant | Отказ 403 без grant | Authorization |
| `JdbcMembershipReader.findByOrganizationAndId` | Java, JDBC | Нет Loyalty HTTP | Lookup state | Не выдаёт proof | Credential |
| `LoyaltyCommandService.getAccountState` | Java, JDBC | Нет HTTP | Persisted projection | Своя транзакция read | D |
| `LoyaltyCommandService.recordPointsPurchase` | Java, JDBC | Нет HTTP | Одна POINTS-команда | Ledger и outbox внутри PR-005 | E |
| `LoyaltyCommandService.recordStampPurchase` | Java, JDBC | Нет HTTP | Одна STAMPS-команда | Ledger и outbox внутри PR-005 | E |
| `LoyaltyCommandService.redeemRewards` | Java, JDBC | Нет HTTP | Одна REWARD_ONLY-команда | Ledger и outbox внутри PR-005 | E |

Имена `verifyCredential` и `issueMemberContext` ниже — целевые контрактные роли. Production-методов с такими именами нет.

## A. Authenticated staff request

Доверие: сессия PR-002 жива, не отозвана, staff `ACTIVE`. Токен — opaque 256-bit, в БД только SHA-256. JWT не используется.

Вход: `Authorization: Bearer`. Не JSON `staffUserId`.

Проверка: `requireBearer`. Пустой, просроченный, отозванный или неактивный staff даёт 401 `UNAUTHENTICATED`.

Данные: `StaffPrincipal`. Финансовые таблицы не читаются.

Граница транзакции: lookup сессии PR-002. Это не транзакция PR-005.

Негативные случаи: нет заголовка; токен другой сессии; session revoked; staff `DISABLED`.

Наблюдаемая ошибка: 401 без указания, какое из условий сработало.

Логи: сам bearer и grant token не писать. `traceId` не содержит PII.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Filter as BearerAuthenticationFilter
  participant Sessions as StaffIdentityService.requireBearer
  Client->>Filter: Authorization Bearer
  alt token accepted
    Filter->>Sessions: requireBearer
    Sessions-->>Filter: StaffPrincipal
    Filter-->>Client: request continues
  else token rejected
    Filter-->>Client: 401 UNAUTHENTICATED
  end
```

| Шаг | Diagram | Участник | Метод | Результат |
| --- | --- | --- | --- | --- |
| 1 | 1 | Client → Filter | `Authorization Bearer` | Токен извлечён или запрос публичный |
| 2 | 2 | Filter → Sessions | `StaffIdentityService.requireBearer` | Поиск по hash |
| 3 | 3 | Sessions → Filter | возврат `StaffPrincipal` | Context установлен |
| 4 | 4 | Filter → Client | продолжение | До Loyalty ещё нет права |
| 5 | 5 | Filter → Client | `401 UNAUTHENTICATED` | Ветка отказа |

## B. Verified membership presentation

Доверие: отдельный provider подтвердил credential. UUID из тела таким доказательством не является.

Вход: opaque credential material плюс organization и location из path плюс уже установленный `StaffPrincipal`.

Проверка: targeted `verifyCredential`. Нет verifier — fail-closed. Недействительное proof — нет доступа к Membership. Fallback на raw UUID запрещён.

Данные: результат proof содержит membership id только после успешной проверки. Материал credential в лог и в ответ не кладётся.

Транзакция: ещё не финансовая.

Негатив: битое proof, чужой tenant, неактивный membership или customer, отозванный credential.

Ошибка: 403 или 404 по правилам `03_ERRORS_AND_IDEMPOTENCY.md`. Баланс и чужой UUID не раскрываются.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Http as FutureLoyaltyBoundary
  participant Proof as verifyCredential
  Client->>Http: credential and path ids
  Http->>Http: read StaffPrincipal
  alt verifier missing or proof invalid
    Http-->>Client: denial without membership
  else proof valid
    Http->>Proof: verifyCredential
    Proof-->>Http: membership binding
  end
```

| Шаг | Diagram | Участник | Метод | Результат |
| --- | --- | --- | --- | --- |
| 1 | 1 | Client → Http | будущий credential request | Путь и proof |
| 2 | 2 | Http | чтение `StaffPrincipal` | Actor только с сервера |
| 3 | 3 | Http → Client | denial | Нет membership id в ответе |
| 4 | 4 | Http → Proof | `verifyCredential` | Целевой контракт |
| 5 | 5 | Proof → Http | membership binding | Только после успеха |

## C. Issuance of short-lived context

Доверие: proof из B и staff из A относятся к одной organization и location.

Вход: binding proof, `StaffPrincipal.sessionId`, organization, location, membership.

Проверка: срок, привязки, активные статусы. TTL числом здесь не задаётся.

Данные: opaque context token. Это не Wallet credential и не bearer staff.

Транзакция: выдача context не открывает финансовую транзакцию и не вызывает `LoyaltyCommandService`.

Негатив: proof уже отозван между B и C; session исчезла.

Ошибка: отказ без выпуска token.

Логи: context token не логировать.

Хранение: stateful или stateless решается отдельным ADR. Этот документ хранилище не выбирает.

```mermaid
sequenceDiagram
  autonumber
  participant Http as FutureLoyaltyBoundary
  participant Proof as verifyCredential
  participant Context as issueMemberContext
  Http->>Proof: verifyCredential
  Proof-->>Http: membership binding
  Http->>Context: issueMemberContext
  alt bindings accepted
    Context-->>Http: opaque context
  else binding rejected
    Context-->>Http: no token
  end
```

| Шаг | Diagram | Участник | Метод | Результат |
| --- | --- | --- | --- | --- |
| 1 | 1 | Http → Proof | `verifyCredential` | Повторная или первичная проверка |
| 2 | 2 | Proof → Http | binding | Membership известен серверу |
| 3 | 3 | Http → Context | `issueMemberContext` | Целевая выдача |
| 4 | 4 | Context → Http | opaque context | Успех без финансового эффекта |
| 5 | 5 | Context → Http | no token | Отказ |

## D. Authorized read

Доверие: context ещё действует и привязан к этой session, organization и location. Read не делает balance spendable.

Вход: context token. `staffUserId` снова из principal, не из JSON.

Проверка: context, затем eligibility PR-005, затем одна команда `getAccountState` для одного asset.

Данные: persisted `AccountState`. Lots, rewards и cycles этот метод не возвращает.

Транзакция: внутри `JdbcAccountStateReader`. HTTP не ставит class-level `@Transactional` на `LoyaltyCommandService`.

Негатив: чужой context, просрочка, revoked assignment, неверный asset.

Ошибка: denial. Виртуальный ноль только после успешной eligibility и program validation, как в PR-005.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Http as FutureLoyaltyBoundary
  participant Core as LoyaltyCommandService.getAccountState
  Client->>Http: context token
  Http->>Http: read StaffPrincipal
  alt context rejected
    Http-->>Client: denial
  else context accepted
    Http->>Core: getAccountState
    Core-->>Http: persisted AccountState
    Http-->>Client: persisted balance
  end
```

| Шаг | Diagram | Участник | Метод | Результат |
| --- | --- | --- | --- | --- |
| 1 | 1 | Client → Http | context token | Не UUID карты |
| 2 | 2 | Http | `StaffPrincipal` | Actor серверный |
| 3 | 3 | Http → Client | denial | Без balance |
| 4 | 4 | Http → Core | `LoyaltyCommandService.getAccountState` | Один asset |
| 5 | 5 | Core → Http | `AccountState` | Persisted projection |
| 6 | 6 | Http → Client | persisted balance | Не `pointsAvailable` |

## E. Authorized financial write

Условно. Пока D-02 открыт, production write не разрешён. Последовательность описывает будущую границу, если появятся и credential gate, и решение D-02, и ровно одна команда.

Доверие: context, principal, authorization и выбранный источник суммы. Источник суммы при варианте A — ввод сотрудника. При B — доверенный POS. До выбора источник не считается доказанным.

Вход: context, `Idempotency-Key`, поля одной команды. Запрещены client program rules.

Проверка: context заново, eligibility внутри PR-005, одна из трёх команд.

Данные: команда получает membership из context и `staffUserId` из principal.

Транзакция: только внутри принятого executor. HTTP не создаёт ledger, operation и outbox и не открывает вторую транзакцию вокруг facade.

Негатив: два financial method в одном HTTP; mixed fields; ambient transaction.

Ошибка: смешанный запрос отклоняется до первого вызова финансового ядра. Ни один financial executor не вызывается.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Http as FutureLoyaltyBoundary
  participant Core as LoyaltyCommandService
  Client->>Http: one command and Idempotency-Key
  Http->>Http: read StaffPrincipal
  alt mixed financial body
    Http-->>Client: rejection before any core call
  else single command allowed
    Http->>Core: one PR-005 method
    Core-->>Http: command result
    Http-->>Client: mapped result
  end
```

| Шаг | Diagram | Участник | Метод | Результат |
| --- | --- | --- | --- | --- |
| 1 | 1 | Client → Http | один HTTP write | Не несколько команд |
| 2 | 2 | Http | `StaffPrincipal` | `staffUserId` для hash |
| 3 | 3 | Http → Client | rejection before any core call | Ни один financial executor не вызван |
| 4 | 4 | Http → Core | ровно один метод `LoyaltyCommandService` | Делегирование |
| 5 | 5 | Core → Http | result | Финал внутри PR-005 |
| 6 | 6 | Http → Client | mapped result | Без пересчёта денег |

## F. Revocation between issuance and execution

Доверие к ранее выданному context не хранится как вечное право. На checkpoint границы запрос отвергается, если к этому моменту session, context, credential, role, assignment, staff, membership или customer уже недействительны.

Эта проверка не устанавливает атомарный порядок между отзывом и финансовым commit для запроса, который checkpoint уже прошёл. Ограниченное утверждение не закрывает продуктовое решение о гонке. Строгое исключение in-flight запроса после отзыва — **BLOCKED UNTIL ADR** R-10.

Различаются пять моментов:

| Момент | Что можно утверждать сейчас |
| --- | --- |
| Результат checkpoint | Недействительные session или context на checkpoint дают отказ до вызова PR-005 |
| Отзыв зафиксирован до checkpoint | Следующая проверка его видит и отвергает запрос |
| Отзыв зафиксирован после checkpoint и до вызова ядра | Текущие PR-002 и PR-005 не дают гарантии, что команда не стартует. `JdbcLoyaltyEligibilityReader` не перечитывает `identity.staff_session` |
| Отзыв одновременно с финансовой транзакцией | Session и credential не покрыты теми же `FOR SHARE` блокировками, что role, assignment, staff, membership и customer |
| Блокировки PR-005 | Внутри своей транзакции ядро блокирует organization, location, membership, customer, staff, роль BARISTA и assignment. Семантику этих блокировок этот документ не меняет |

Возможная гонка при уже принятой архитектуре: граница признала session живой; logout записал `revoked_at`; граница вызвала финансовую команду; PR-005 проверил staff, роль и assignment и не проверил session; транзакция команды может закоммититься.

Вход: context, выданный в C, и bearer текущей session.

Данные checkpoint: отказ до ядра не открывает финансовую транзакцию. Данные гонки после checkpoint этим пакетом не объявляются невозможными.

Ошибка checkpoint: denial без credential material. Уже закоммиченная другая команда этим отказом не откатывается.

Логи: не писать отозванный token.

```mermaid
sequenceDiagram
  autonumber
  participant Client
  participant Http as FutureLoyaltyBoundary
  participant Session as identity.staff_session
  participant Core as LoyaltyCommandService
  Client->>Http: previously issued context
  Http->>Session: checkpoint session and context
  alt invalid at checkpoint
    Http-->>Client: denial
  else valid at checkpoint
    Session->>Session: later revoke may commit
    Http->>Core: single method
    Core-->>Client: result or core denial
  end
```

| Шаг | Diagram | Участник | Метод | Результат |
| --- | --- | --- | --- | --- |
| 1 | 1 | Client → Http | previously issued context | Повтор после выдачи |
| 2 | 2 | Http → Session | checkpoint session and context | Проверка только на этот момент |
| 3 | 3 | Http → Client | denial | Отказ, если checkpoint уже видит отзыв |
| 4 | 4 | Session → Session | later revoke may commit | Гонка после checkpoint не запрещена текущим ядром |
| 5 | 5 | Http → Core | `LoyaltyCommandService` single method | Вызов возможен, если checkpoint был успешен |
| 6 | 6 | Core → Client | result or core denial | Ядро не перечитывает `identity.staff_session` |

## Authorization

Opaque bearer сохраняется. JWT вместо него не проектируется.

Opaque bearer проверяется фильтром PR-002 в начале запроса: hash, `revoked_at`, `expires_at`, staff `ACTIVE`. Этот checkpoint не является блокировкой `identity.staff_session` внутри финансовой транзакции PR-005.

BARISTA и активный assignment нужны для location-операции. ADMIN без действующего `X-Admin-Grant` не обходит MFA и не получает право на будущую loyalty-операцию только из роли.

Organization и location берутся из path и сверяются с context. Path id не становится доверенным сам по себе.

Context Membership не разрешает покупку. Покупка требует отдельную authorization и закрытый D-02.

## Credential design

Целевой интерфейс, не реализация:

- production verifier подтверждает credential provider-agnostic способом;
- dev/test signed fixture — отдельный режим;
- production feature flag не принимает dev credential;
- отсутствие verifier означает отказ;
- отсутствие valid proof означает отсутствие доступа к Membership;
- raw membership UUID не используется как запасной путь;
- expiry и revocation, которые протокол делает наблюдаемыми, проверяет сервер на checkpoint;
- действительная подпись сама по себе не отвергает повторное предъявление скопированного статического QR.

Тестовая подпись не является production secret. Точный алгоритм подписи, anti-replay, ротация и TTL остаются R-10. Утверждённых чисел в принятых источниках нет. Пока ADR не задал исполнимый anti-replay, исход copied credential помечен `EXPECTED RESULT TO BE DEFINED BY R-10 ADR`, а реализация заблокирована.

## Threat model

| Угроза | Мера в контракте | Уже в коде |
| --- | --- | --- |
| Подмена `staffUserId` в JSON | Игнорировать JSON actor | HTTP Loyalty нет; фильтр principal есть |
| UUID чужого Membership | Запрет endpoint без proof | Lookup сам по себе недостаточен |
| Replay credential | Подпись не равна anti-replay. Исход copied static QR задаёт R-10 | Нет |
| Replay context после revoke | Отказ, если checkpoint уже видит отзыв. Гонка после checkpoint не закрыта | Нет context. PR-005 не читает `identity.staff_session` |
| Context на другой location | Привязка location | Нет |
| Украденный staff bearer | Отзыв session; короткий admin grant уже 10 минут для admin | Session revoke есть; loyalty scope нет |
| Dev credential в production | Fail-closed | `ProductionProfileGuard` запрещает dev credentials профиля, но не Loyalty verifier: verifier ещё нет |
| Cross-tenant context | Organization binding | Eligibility PR-005 есть, context нет |
| Токен в логах | Запрет bearer, grant, credential, context | PR-002 запрещает логировать bearer |
| Две финансовые команды одним HTTP | Отказ до первого вызова financial executor | Команды разделены, HTTP нет |
