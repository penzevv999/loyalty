# 04 — Acceptance matrix

**Статус:** `DRAFT — NOT APPROVED FOR IMPLEMENTATION`  
**Статус знания:** `DRAFT — ARCHITECT REVIEW REQUIRED`

Ни одна строка ниже не является уже написанным тестом. Существующие 261 теста PR-005 остаются регрессией ядра и не закрывают HTTP-сценарии.

Уровни:

- `CONTRACT` — будущая проверка adapter validation, authorization, числа вызовов и отсутствия вызова ядра после отклонённого смешанного запроса. Такой тест не доказывает атомарность базы.
- `POSTGRESQL` — будущий тест через реальную цепочку HTTP там, где gate D это требует, против PostgreSQL 17 и Testcontainers. H2 не допускается. Сравнивается зафиксированное состояние, включая rollback и отсутствие частичных эффектов.

## Структурный снимок

Для PostgreSQL-сценариев отказа, denial, conflict и replay снимок до и после покрывает семь наборов:

1. `loyalty.account`
2. `loyalty.points_lot`
3. `loyalty.stamp_cycle`
4. `loyalty.reward`
5. `loyalty.ledger_entry`
6. `loyalty.operation`
7. `infrastructure.outbox_event`

Снимок обнаруживает вставку, удаление и изменение существующих строк. Сравниваются значения, а не только число строк. Порядок детерминированный. SQL NULL сохраняется как NULL.

Наблюдаемые значения включают balance и version счёта; remaining и status лота; progress, status и threshold цикла; status награды и её причинную ссылку; sequence и delta проводки; status операции, request hash и response snapshot; событие, payload и status outbox.

Для отрицательного cross-tenant сценария сравниваются и запрошенный tenant, и защищённый чужой tenant, если сценарий его называет.

Фраза «снимок без committed-эффекта этой попытки» означает равенство этих значений до и после зафиксированной попытки. Она не утверждает, что внутри откатической транзакции строка operation никогда не вставлялась. Не каждый отказ PR-005 обязан оставлять ноль строк operation, если принятый контракт ядра этого не гарантирует. `INSUFFICIENT_POINTS` сегодня возникает после резервирования operation и откатывается вместе с транзакцией, потому что `LoyaltyFailure` — unchecked exception. Наблюдаемое доказательство — равенство committed-снимка, а не запрет промежуточной вставки.

Для успешного replay снимок до и после самого повтора не показывает вторую operation. Business-поля ответа совпадают с сохранённым snapshot первой команды, даже если позже законная операция уже изменила текущий balance.

## Authentication

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-01 | Запрос без bearer | Есть location и BARISTA, токен не передан | POST будущего Loyalty route | 401 `UNAUTHENTICATED` | Нет финансовых строк | CONTRACT |
| PR6-AC-02 | Неизвестный bearer | Токен не соответствует сессии | Тот же route | 401 `UNAUTHENTICATED` | Нет финансовых строк | POSTGRESQL |
| PR6-AC-03 | JSON staffUserId игнорируется | Живая сессия A; тело содержит staffUserId B | Команда с Idempotency-Key | Actor и hash используют principal A | Строка idempotency, если commit вообще разрешён gate, содержит staff A | POSTGRESQL |

## Authorization

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-04 | Нет роли BARISTA | ACTIVE staff без ACTIVE BARISTA | Location Loyalty route | 403 `ACCESS_DENIED` | Нет финансовых строк | POSTGRESQL |
| PR6-AC-05 | Нет assignment | BARISTA без ACTIVE assignment на location | Location Loyalty route | 403 `ACCESS_DENIED` | Нет финансовых строк | POSTGRESQL |
| PR6-AC-06 | ADMIN без MFA grant | Роль ADMIN, bearer есть, `X-Admin-Grant` нет | Будущий admin Loyalty route, если он появится | 403 `ACCESS_DENIED` | Нет финансовых строк | POSTGRESQL |
| PR6-AC-07 | Context не даёт права на покупку | Действующий context, D-02 всё ещё открыт либо authorization снята | POST purchase | Отказ до `LoyaltyCommandService` | Нет финансовых строк | CONTRACT |

## Tenant isolation

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-08 | Чужая organization в path | Principal привязан к org A, path org B. Оба tenant существуют | Любой Loyalty route | 403 `ACCESS_DENIED` без данных B | Структурные снимки A и B без committed-эффекта этой попытки | POSTGRESQL |
| PR6-AC-09 | Чужой operation id | Operation принадлежит org B | GET operation | 404 `NOT_FOUND` | Ответ без snapshot B. Снимки A и B не изменены этой попыткой | POSTGRESQL |

## Forged membership

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-10 | UUID вместо credential | Активный membership той же org, proof отсутствует | POST member-contexts с одним UUID | Отказ, context не выдан | Нет context-записи, если хранилище появится; нет финансовых строк | POSTGRESQL |
| PR6-AC-11 | Подмена membership в context | Context выдан на membership A | Повтор с телом membership B | Сервер использует binding A либо отвергает конфликт | Команда не исполняется для B | POSTGRESQL |

## Invalid credential

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-12 | Битый credential | Verifier включён в test profile | POST member-contexts | Отказ без membership в теле | Нет финансовых строк | CONTRACT |
| PR6-AC-13 | Verifier отсутствует | Production-like конфиг без verifier | POST member-contexts | Fail-closed | Нет финансовых строк | CONTRACT |

## Expired or revoked context

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-14 | Истёкший context | Context выдан и срок, заданный будущим ADR, прошёл | Read или write | Отказ | Нет новой финансовой мутации | POSTGRESQL |
| PR6-AC-15 | Отозванный context | Context отозван после выдачи | Та же операция | Отказ по последовательности F | Нет новой финансовой мутации | POSTGRESQL |

Число TTL в этих тестах появится только после ADR. До ADR сценарий PR6-AC-14 остаётся критерием, а не исполняемым тестом.

## Cross-location reuse

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-16 | Context другой location | Staff имеет ACTIVE assignment и на A, и на B. Context выдан на A. Отказ не объясняется отсутствием assignment | Запрос на location B | Отказ именно из-за несовпадения context и location | Снимки A и B без committed-эффекта этой попытки | POSTGRESQL |

## Stolen token

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-17 | Украденный bearer после revoke | Сессия отозвана | Повтор с тем же bearer | 401 `UNAUTHENTICATED` | Нет новых финансовых строк | POSTGRESQL |
| PR6-AC-18 | Украденный context без исходной session | Context скопирован, session исходного staff отозвана | Read | Отказ | Нет balance в ответе | POSTGRESQL |

## Dev credential rejected in production

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-19 | Test signature в production | Профиль production, fixture verifier выключен | POST member-contexts с dev credential | Fail-closed | Fixture secret не записан | CONTRACT |

## Staff role and session revocation

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-20 | Роль снята после login | BARISTA был ACTIVE, роль деактивирована | Location route | 403 `ACCESS_DENIED` | Нет финансовых строк | POSTGRESQL |
| PR6-AC-21 | Session revoke виден на checkpoint | Context выдан, затем session revoked, и только после этого начинается запрос | Write | Отказ на checkpoint до вызова PR-005 | Снимок без committed-эффекта этой попытки. Гонка после checkpoint не считается пройденной этим критерием | POSTGRESQL |

## HTTP error mapping

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-22 | Различие синтаксиса | Живой bearer | Нечитаемый JSON и отдельно неверный UUID в path | JSON даёт 422 `VALIDATION_ERROR`. Path type mismatch даёт 400 `BAD_REQUEST`, как текущий `MethodArgumentTypeMismatchException` | CONTRACT не доказывает снимок базы | CONTRACT |
| PR6-AC-23 | Клиентский отказ и server-owned отказ | Команда доходит до PR-005 | Write, когда gate C открыт | `INSUFFICIENT_POINTS` остаётся 422 без balance. `INVALID_RULES`, `ACCOUNT_RECONCILIATION_REQUIRED` и `MULTIPLE_ACTIVE_STAMP_CYCLES` дают 500 `INTERNAL_ERROR` без правил, сумм и id | Committed-снимок попытки с откатом равен снимку до неё | POSTGRESQL |
| PR6-AC-24 | Transient conflict | PR-005 вернул `TRANSIENT_CONFLICT` | Повтор | 503 `TRANSIENT_CONFLICT` | Нет обещания 429 | POSTGRESQL |
| PR6-AC-25 | Idempotency conflict | Тот же ключ и другой canonical hash | Повтор | 409 `IDEMPOTENCY_KEY_REUSED` без snapshot | Первая operation, её hash и response snapshot не изменены. Второй committed operation нет | POSTGRESQL |

## No PII leakage

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-26 | Ошибка без секретов | Любой отказ | Снять тело и тестовый log sink | Нет bearer, grant, credential, context token, SQLSTATE, чужого UUID и balance | Audit не содержит credential material | CONTRACT |

## No financial mutation on denial

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-27 | Отказ до ядра | Невалидный context на checkpoint | Write | HTTP denial до вызова financial executor | Семь наборов снимка без committed-эффекта этой попытки | POSTGRESQL |
| PR6-AC-28 | Eligibility отказ | Membership деактивирован после выдачи context и до checkpoint | Write | Denial по маппингу `MEMBERSHIP_NOT_ACTIVE` | Committed-снимок без эффекта этой попытки. Критерий не распространяет ту же атомарность на session revoke после checkpoint | POSTGRESQL |

## Idempotent replay and concurrency

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-29 | Повтор того же ключа | Первая команда `COMPLETED`. Допустима позже законно выполненная другая команда, изменившая balance | Тот же canonical payload и тот же actor. Подслучаи: новый валидный context с теми же bindings; новая session того же staff | Business-поля совпадают с сохранённым snapshot первой команды, не с текущим balance. `traceId` и заголовки могут отличаться | Снимок до и после повтора не добавляет вторую operation и не меняет snapshot первой | POSTGRESQL |
| PR6-AC-30 | Параллельный тот же ключ | Два запроса одновременно | Один ключ и один hash | Один commit и один replay либо `RETRY_IN_PROGRESS` | Не больше одной operation | POSTGRESQL |
| PR6-AC-31 | Смена actor или payload | Ключ использован staff A | Staff B шлёт тот же ключ. Отдельный подслучай: тот же actor меняет financial payload | 409 без snapshot A | Нет второй committed operation и нет утечки ответа A. Смена только context token при том же staff и том же payload не является этим conflict | POSTGRESQL |
| PR6-AC-32 | Обрыв после commit | Клиент не получил ответ, команда `COMPLETED`. Context мог истечь между попытками | Повтор только прежним ключом и прежним payload, если checkpoint context ещё успешен | Replay сохранённого business result. Если context на checkpoint уже недействителен, отказ происходит до PR-005 | Успешный replay не создаёт вторую operation. Новый ключ этому сценарию не назначается | POSTGRESQL |
| PR6-AC-33 | Потеря ответа не порождает новый ключ | Команда могла закоммититься, HTTP-ответ потерян. Публичного request-status service нет | Клиентская инструкция восстановления | Повтор использует исходный Idempotency-Key. Контракт не предлагает новый ключ. `NOT_FOUND` не считается установленным ответом отсутствующего status-сервиса. Сознательная смена ключа не обещает дедупликацию | CONTRACT проверяет правило восстановления. Будущий POSTGRESQL после разрешённого write показывает, что два разных ключа не схлопываются в одну operation | CONTRACT |

Byte-for-byte равенство всего HTTP-ответа, включая `traceId`, не является критерием PR6-AC-29.

## Financial boundary

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-34 | Две финансовые команды в одном HTTP | Тело содержит purchase и reward | POST | Отказ до первого вызова financial core. Ноль вызовов всех financial executors | CONTRACT считает вызовы. Committed operation, ledger и outbox не меняются. Запрет не сводится к пропуску только второй команды | CONTRACT |
| PR6-AC-35 | HTTP не считает деньги | Правила программы только в `program_version` | Успешный write после gate C | Результат равен результату одной команды PR-005 | Ledger написан trigger-путём ядра | POSTGRESQL |
| PR6-AC-36 | Нет второй транзакции вокруг facade | HTTP adapter вызывает `LoyaltyCommandService` | Write при уже открытой внешней транзакции | Executor отвергает ambient transaction | Commit внешней транзакции не создаёт ledger | POSTGRESQL |
| PR6-AC-37 | Нет внешней сети внутри команды | Команда PR-005 исполняется | Наблюдать вызовы adapter | Внутри транзакции executor нет POS и Wallet I/O | Outbox только локальная вставка | CONTRACT |

## Public surface and regression

| ID | Scenario | Preconditions | Action | Expected HTTP/domain result | DB assertions | Test level |
| --- | --- | --- | --- | --- | --- | --- |
| PR6-AC-38 | Нет анонимного Loyalty route | Приложение поднято | Запрос без bearer на каждый объявленный Loyalty path | 401, не 200 | Нет финансовых строк | CONTRACT |
| PR6-AC-39 | PR-005 не задет | Исходники ядра не менялись этим срезом | Существующий suite PR-005 | Все прежние тесты проходят | V1–V4 без новой миграции | POSTGRESQL |

PR6-AC-39 исполняется только в PR-006-D. До приёмки PR-006-A suite заново не запускается этим пакетом документов.

## Подслучаи без новых ID

Новых критериев PR6-AC-40 и далее нет. Подслучаи остаются внутри PR6-AC-01–PR6-AC-39. Фикстуры не должны падать раньше по несвязанной причине: organization и location активны, оба staff активны и назначены, membership и customer активны, если проверяется именно привязка context.

### Credential, родители PR6-AC-12, PR6-AC-13, PR6-AC-19

- Поддельный credential и credential с нарушенной целостностью отвергаются. Membership в ответе нет. Financial executor не вызывается.
- Dev/test credential в production отвергается. Отсутствующий production verifier даёт fail-closed.
- Скопированный статический QR и повторное предъявление того же credential: действительная подпись сама по себе не обязывает сервер отклонить повтор. Исход: **EXPECTED RESULT TO BE DEFINED BY R-10 ADR**. Реализация заблокирована.
- Истёкший credential и отозванный credential: если протокол делает срок или отзыв наблюдаемыми на checkpoint, запрос отвергается. До ADR конкретный механизм не выбран.
- Context, выданный до отзыва credential: следующий checkpoint отвергает его, когда отзыв уже наблюдаем. Распространение отзыва на уже выданный context и гонка после checkpoint остаются в R-10.

### Привязка context

- PR6-AC-18, две session: одновременно живы session A и session B одного активного staff. Context выдан для session A. Повтор в session B отвергается, хотя staff тот же.
- PR6-AC-11, два staff: Staff A и Staff B оба валидные BARISTA с ACTIVE assignment на одну и ту же location. Context принадлежит A. B не может его использовать.
- PR6-AC-16, две location: один staff имеет валидные assignment на location A и location B. Context принадлежит A. Доступ через B отвергается из-за несовпадения context, а не из-за отсутствия assignment.
- PR6-AC-08, два tenant: context организации A не используется в организации B. Actor и ресурсы иначе валидны для своего tenant. Снимки обоих tenant без эффекта этой попытки.

### Отзыв, родители PR6-AC-20, PR6-AC-21 и PR6-AC-28

- Session отозвана после выдачи context и до нового запроса: checkpoint отвергает запрос.
- Роль отозвана, assignment отозван, staff деактивирован: отказ authorization. Внутри уже начатой финансовой транзакции PR-005 эти строки покрыты `FOR SHARE`.
- Membership деактивирован и customer деактивирован: отказ по маппингу скрытого ресурса или eligibility. Эти строки тоже блокируются ядром внутри своей транзакции.
- Credential revocation, которая должна погасить уже выданные context: наблюдаемый на checkpoint отзыв даёт отказ. Строгая гарантия для всех уже выданных context — **BLOCKED UNTIL ADR**.
- Отзыв после checkpoint и до вызова команды: ожидаемый временной исход задаёт R-10. Этот критерий не объявляет атомарный запрет commit. Он не считается проваленным или пройденным по числу новых operation, пока ADR не выбрал семантику гонки.
