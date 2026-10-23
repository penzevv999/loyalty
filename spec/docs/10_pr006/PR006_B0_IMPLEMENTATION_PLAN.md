# PR-006-B0 — Implementation plan

**Статус:** `DRAFT — IMPLEMENTATION NOT AUTHORIZED`

Этот файл предлагает последовательность будущих срезов. Он не разрешает Java, тесты, Gradle, Flyway, V5, HTTP, Wallet и PR-006-B. Архитектура R-10 принята с условиями. Реализация начинается только после отдельного разрешения архитектора.

Master-система — модульный монолит `dev.loyalty.platform`. Identity владеет credential, challenge и MemberContext. PR-002 владеет `identity.staff_session`. PR-005 владеет финансовым commit и этим планом не меняется. Wallet и POS не подключены. Вызывающая сторона не передаёт секреты и не выбирает `staffUserId`.

## Матрица доказательств

| ID | Решение или правило | Источник доказательства | Статус знания | Владелец следующего действия |
| --- | --- | --- | --- | --- |
| DEC-B0-01 | Архитектура R-10 принята с условиями, реализация не разрешена | `ADR_R10_CREDENTIAL_MEMBER_CONTEXT.md`, статус после R10.R2 | Подтверждено документом | Архитектор, отдельное разрешение PR-006-B |
| DEC-B0-02 | Claim занимает только проверенный challenge и ровно одну строку | ADR, алгоритм потребления и R10-AT-02 | Целевое решение, кода нет | Будущий срез B0-S1 после разрешения |
| DEC-B0-03 | Production verifier отсутствует и обязан быть fail-closed | ADR, протокол D; `ProductionProfileGuard` | Подтверждено для guard. Verifier не написан | Отдельный holder-channel gate |
| DEC-B0-04 | V5 не создана и этим планом не разрешена | Каталог `src/main/resources/db/migration`, D-07 | Подтверждено | Архитектор, отдельное разрешение миграции |
| DEC-B0-05 | Числа TTL не утверждены | ADR, кандидаты срока | Открытый вопрос | Архитектор |
| DEC-B0-06 | Audit действий context нет в allowlist | `JdbcAuditWriter`; R-14 | Подтверждено | R-14, не первый срез |

## B0.1 — Minimal security foundation

Наименьший срез Identity не требует production Wallet. Он проверяет транзакцию выдачи на уже существующих session PR-002 и на будущих строках Identity. Криптографический production verifier в этот срез не входит.

Кандидаты классов, их ещё нет:

| Класс или интерфейс | Роль |
| --- | --- |
| `dev.loyalty.platform.identity.application.MemberContextIssuer` | Одна транзакция Identity: проверка session, чтение credential, claim challenge, замена context |
| `dev.loyalty.platform.identity.domain.HolderProofVerifier` | Порт проверки proof. В `src/main` для production только отказ |
| `dev.loyalty.platform.identity.credential.FailClosedHolderProofVerifier` | Реализация порта, которая всегда отклоняет proof. Не содержит тестовый ключ |
| `dev.loyalty.platform.identity.credential.JdbcMembershipCredentialStore` | Чтение и блокировка `identity.membership_credential` |
| `dev.loyalty.platform.identity.credential.JdbcCredentialChallengeStore` | Условный `UPDATE ... RETURNING` одного challenge |
| `dev.loyalty.platform.identity.credential.JdbcMemberContextStore` | Гашение прежнего context пары и вставка нового |

Тестовая реализация `HolderProofVerifier` допустима только в `src/test`. Она не регистрируется в профиле `prod` и не называется production verifier.

Обязательные данные выдачи берутся не из самостоятельных полей клиента:

- `staffUserId` и `sessionId` из `StaffPrincipal`;
- `organizationId` из доверенного path, тот же, что у credential и challenge;
- `challengeId`, hash nonce, purpose, membership, `credentialId` и `credentialEpoch` из строки challenge и авторитетной строки credential;
- proof только как вход порта проверки. Сырой proof, nonce и token в таблицы не пишутся.

Минимальная persistence — три таблицы раздела B0.2. Без них срез неисполняем. Пока миграция не разрешена, классы не пишутся.

Инварианты базы:

- сырой bearer, context token, nonce и proof не хранятся;
- hash challenge уникален;
- `consumed_at` не обнуляется очисткой;
- успех claim — ровно одна строка с точным `challenge_id` и hash проверенного proof;
- ноль строк или несовпадение привязки откатывает транзакцию;
- другой ожидающий challenge того же scope не обновляется;
- не больше одного действительного context на `(staff_session_id, membership_id)`;
- context хранит `credential_id` и `credential_epoch`;
- частичный уникальный индекс с `now()` не используется.

Зависимости PR-002, без изменения его контракта:

- `OpaqueTokens.generate` и `OpaqueTokens.sha256`: 32 байта, в базе только SHA-256;
- `identity.staff_session` блокируется `FOR UPDATE` до credential, challenge и context;
- logout пишет `revoked_at` и не удаляет context;
- `ProductionProfileGuard` остаётся запретом dev credentials в `prod`.

Порядок блокировок не переворачивается: session, credential, challenge, context. Ротация, когда она появится, берёт только строку credential.

Негативные случаи первого среза:

- proof уже потреблённого N1 при ожидающем N2 того же scope не создаёт context и не меняет N2;
- два одновременных claim одного challenge дают одного победителя;
- подмена `challenge_id` при чужом hash nonce даёт ноль строк;
- отозванная или просроченная session не фиксирует новый context;
- если выдача закоммитилась раньше logout, строка context может остаться, а следующий checkpoint её отвергает;
- context epoch v1 отвергается после отзыва или ротации v1, даже если v2 активна;
- UUID Membership, переданный как proof, не создаёт context;
- неверный proof не ставит `consumed_at`;
- сбой после занятия challenge и до commit откатывает оба изменения;
- финансовый executor не вызывается.

Критерии приёмки этого среза, если его отдельно разрешат:

- R10-AT-02 на PostgreSQL 17;
- атомарный rollback потребления и замены context;
- один действительный context на пару session и membership, включая замену location;
- оба порядка logout и выдачи из ADR, без обещания физического удаления строки;
- сравнение epoch без финансового эффекта;
- production-сборка не содержит успешной реализации `HolderProofVerifier`;
- семь финансовых таблиц и `infrastructure.outbox_event` без изменений в негативных случаях.

R10-AT-04 не исполняется, пока архитектор не утвердит числа TTL. Тест может задавать явный `expires_at` в прошлом и будущем. Это проверка предиката, не выбор срока продукта.

## B0.2 — Persistence proposal

Ниже кандидат будущей миграции `V5__identity_credential_context.sql`. Файл не создаётся. V1–V4 не меняются. Имена остаются кандидатами ADR.

### `identity.membership_credential`

Авторитетный реестр. Wallet сюда не пишет вторую копию статуса.

| Элемент | Кандидат |
| --- | --- |
| Ключ | `credential_id uuid` primary key |
| Tenant | `organization_id` FK на `organizations.organization(id)` |
| Membership | составной FK `(organization_id, membership_id)` на `customers.membership (organization_id, id)` |
| Проверка | ссылка на ключ проверки или материал только verification key. Приватный ключ держателя не хранится |
| Жизненный цикл | `epoch bigint`, `status`, `revoked_at`, `created_at`, `rotated_at` |
| Уникальность | один активный credential на `(organization_id, membership_id)` не фиксируется этим планом как единственно возможный: ADR требует один реестр и сравнение epoch, а не запрет истории версий. Старая строка остаётся адресуемой по `credential_id` |
| Индекс | `(organization_id, membership_id, status)` |

### `identity.credential_challenge`

| Элемент | Кандидат |
| --- | --- |
| Ключ | `challenge_id uuid` primary key |
| Привязка | `organization_id`, `membership_id`, `credential_id`, `credential_epoch`, `purpose` |
| Секрет | `nonce_sha256 bytea` длиной 32 байта, unique. Сырого nonce нет |
| Срок | `expires_at timestamptz`, `consumed_at timestamptz` |
| Индекс claim | уникальность `challenge_id` уже в primary key. Дополнительный индекс для поиска ожидающих: `(credential_id, purpose, expires_at)` где `consumed_at is null` |
| Claim | `UPDATE` только строки с этим `challenge_id`, тем же hash, purpose, organization, membership, credential, epoch, `consumed_at is null` и `expires_at` больше времени БД. `RETURNING` обязан вернуть одну строку |

### `identity.member_context`

| Элемент | Кандидат |
| --- | --- |
| Ключ | `id uuid` primary key |
| Секрет | `token_sha256 bytea` длиной 32 байта, unique. Сырого token нет |
| Привязки | `organization_id`, `location_id`, `membership_id`, `staff_user_id`, `staff_session_id`, `credential_id`, `credential_epoch` |
| Срок | `issued_at`, `expires_at`, `revoked_at` |
| Tenant | чтение всегда с `organization_id`. Location FK на `organizations.location (organization_id, id)`. Session FK на `identity.staff_session(id)`. Staff FK на `identity.staff_user(id)` |
| Уникальность | частичный уникальный индекс `(staff_session_id, membership_id)` где `revoked_at is null`. В предикат индекса не входит `now()` |
| Checkpoint | индекс по `token_sha256` уже задан уникальностью |

Совместимость миграции:

- только новые таблицы схемы `identity`;
- нет изменений `loyalty.*`, `identity.staff_session` и V1–V4;
- FK не дают Loyalty писать эти строки;
- прикладная роль та же, которая уже пишет session. Публичный `GRANT` не предлагается;
- откат миграции этим планом не описывается как автоматический: применённый Flyway не редактируется.

Связь: challenge ссылается на credential и его epoch. Context хранит тот же `credential_id` и epoch, которые были в успешной строке claim. Потребление challenge и вставка context — одна транзакция. Отдельного финансового ключа у этих таблиц нет.

Конкуренция: `SELECT ... FOR UPDATE` по `identity.staff_session`, затем строка credential, затем условный update challenge, затем строки context пары. Logout по-прежнему блокирует только session.

## B0.3 — Test boundaries

| Контур | Что доказывает | Что не доказывает |
| --- | --- | --- |
| Java unit и contract | Предикат выбора строки, отказ порта proof, запрет UUID как proof, отсутствие вызова финансового порта | Атомарность PostgreSQL и реальный `FOR UPDATE` |
| PostgreSQL 17 и Testcontainers | N1/N2, rollback, epoch, уникальность context, FK tenant, отсутствие сырого секрета | HTTP status и filter chain |
| Конкурентные транзакции | Один победитель одного challenge. Две выдачи одной пары оставляют один действительный context. Logout первым не даёт зафиксировать новый context | Отмену уже прошедшей Policy A финансовой команды |
| Spring Web и Spring Security | Пока не входят в B0-S1: публичного route нет. Позже только реальные filter chain, bearer и `StaffPrincipal` | Не заменяются mock controller |

Структурный снимок негативного теста — семь наборов PR-006: `loyalty.account`, `points_lot`, `stamp_cycle`, `reward`, `ledger_entry`, `operation`, `infrastructure.outbox_event`. Контрактный тест считает вызовы финансового порта нулём. Он не заменяет снимок базы.

## B0.4 — Dependencies and STOP gates

Можно реализовать и протестировать без Wallet, после отдельного разрешения среза и миграции:

- реестр credential с тестовой строкой, созданной фикстурой теста;
- выпуск challenge со сроком, заданным тестом;
- claim и замена context;
- fail-closed порт proof в `src/main`;
- тестовый verifier только в `src/test`.

Требует подтверждённого holder channel:

- успешная проверка настоящего ключа держателя;
- enrollment, который привязывает ключ к Membership;
- любое включение production verifier;
- утверждение, что обычный Wallet pass достаточен. Сейчас это NOT VERIFIED.

Требует R-14:

- запись audit выдачи, отказа и отзыва context;
- новое значение allowlist `JdbcAuditWriter`.

Первый срез audit не пишет. Неизвестный action сегодня бросает `IllegalArgumentException`.

Требует отдельного ADR или разрешения миграции:

- файл V5;
- числа TTL;
- принятие остаточного риска Policy A для production;
- Policy B и любое чтение session внутри транзакции PR-005;
- публичные operational endpoints;
- D-02 и purchase write.

Строго запрещено в production:

- принимать dev или test credential;
- fail-open при отсутствии verifier;
- fallback на UUID Membership или статический QR;
- хранить сырой token, nonce, proof, телефон или bearer;
- открывать финансовый HTTP;
- менять PR-005, V1–V4 или executors;
- считать архитектурную приёмку R-10 разрешением реализации.

Существующие STOP в `05_IMPLEMENTATION_GATES.md` и в разделе 13 ADR сохраняются.

## B0.5 — First implementation recommendation

Рекомендуемый первый срез: **B0-S1, внутренняя выдача MemberContext**.

Состав, если архитектор разрешит и срез, и миграцию отдельно:

- кандидат V5 ровно из трёх таблиц B0.2;
- классы B0.1;
- PostgreSQL-тесты N1/N2, одного победителя, отката, epoch и двух порядков logout;
- ни одного публичного route;
- ни одного изменения PR-005;
- ни одного Wallet SDK;
- ни одного production verifier и ни одного тестового ключа в `src/main`;
- ни одного пути, где UUID Membership заменяет proof.

Поверхность изменений ограничена новыми классами Identity, новыми тестами и одним новым файлом миграции. Существующие контроллеры, `LoyaltyCommandService`, eligibility, `StaffIdentityService.logout` и V1–V4 не редактируются.

Критерии приёмки — список B0.1. Срез не разрешён этим документом.

Следующие срезы, тоже не разрешённые:

| Срез | Содержание | Почему не первый |
| --- | --- | --- |
| B0-S2 | Внутренний checkpoint context перед портом команды, без открытия HTTP | Имеет смысл после живой выдачи |
| B0-S3 | HTTP security chain для выдачи и отказа | Требует отдельного контракта route и не входит в минимальную базу |
| Позже | Production holder, TTL, R-14, остаточный риск, D-02, PR-006-C | Отдельные gates |

## Открытые вопросы

| ID | Вопрос | Владелец |
| --- | --- | --- |
| B0-Q1 | Числа TTL challenge и context | Архитектор |
| B0-Q2 | Канал держателя и enrollment | Product owner и REL-01 |
| B0-Q3 | Разрешение V5 и среза B0-S1 | Архитектор |
| B0-Q4 | Принятие остаточного риска Policy A для production | Архитектор, отдельный gate |
| B0-Q5 | Действия audit | R-14 |

Публичный контракт не меняется: Loyalty HTTP не добавляется. Внутренняя доработка обязательна для будущего разрешённого среза: новые таблицы Identity, порт proof и транзакция выдачи. Сейчас эта доработка не начата.
