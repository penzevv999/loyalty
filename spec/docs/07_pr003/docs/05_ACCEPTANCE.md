# PR-003 — Definition of Done / обязательная тестовая матрица

Все DB, lease и transaction проверки выполнять с реальной PostgreSQL **17/Testcontainers**, не H2/Mockito. Fake `OutboxTransport` допустим только на внешней границе; consumer dedup проверять реальной test-only таблицей. Тесты независимы, очищают фикстуры, не держат транзакцию на всё время `pollOnce`.

## Gate A — миграция / schema

| ID | Обязательная проверка |
|---|---|
| OBX-01 | Чистая DB применяет Flyway V1→V2→V3 SUCCESS, ровно три версии; повторный `migrate()` не создает новых записей |
| OBX-02 | V1/V2 байтово неизменны по текущему baseline, V3 runtime совпадает с supplied SQL candidate; семь Loyalty-таблиц отсутствуют |
| OBX-03 | Ровно одна новая таблица `infrastructure.outbox_event`, 3 индекса и trigger, ограничения JSON object, lease all-or-none, success/dead exclusive, попыток; UPDATE immutable envelope / DELETE отвергаются, служебные UPDATE работают |
| OBX-04 | Nullable organization_id работает для платформенного события; тестовый tenant producer явно передает orgId, writer сохраняет scope без потерь. Outbox сам не авторизует tenant. |

## Gate B — writer / atomicity

| ID | Обязательная проверка |
|---|---|
| OBX-05 | В одной transaction insert test business row + Outbox event; commit сохраняет оба |
| OBX-06 | Rollback caller transaction убирает и business row и Outbox event |
| OBX-07 | Ошибка Outbox insert (например, конфликт с другим payload) откатывает business row; no partial commit |
| OBX-08 | Writer без active write transaction или в read-only transaction отклоняет вызов; no independent autocommit |
| OBX-09 | Повтор same event UUID+identical full contents no-op, без изменения payload, created_at, attempts, delivery state; changed contents under same ID → explicit conflict/rollback |
| OBX-10 | Два параллельных writer с одним ID корректно сериализуются unique PK; changed payload не маскируется успешной идемпотентностью |
| OBX-11 | Payload не object, >64 KiB, missing required fields, неправильный type/version отклоняются без записи; SQL binding защищено |

## Gate C — workers, leases, ack

| ID | Обязательная проверка |
|---|---|
| OBX-12 | Два конкурентных worker вызывают claim; один event не имеет одновременно двух действительных lease; два разных event распределяются без duplicate claim |
| OBX-13 | Claim increments attempt_count exactly once, sets owner/token/until, сохраняет payload, `created_at` и event ID |
| OBX-14 | `next_attempt_at` в будущем блокирует claim; published/dead вообще не claim'ятся |
| OBX-15 | Deliver вызывается **после** claim commit и **без active DB transaction**, sink can see committed event; никаких network side effects внутри business transaction |
| OBX-16 | Sink reports durable success → fencing ACK sets published_at and clears lease; identical second ACK does not mutate |
| OBX-17 | Slow worker A: lease expired, worker B reclaims with NEW token; A ACK и A NACK CAS return zero, B alone can update row |
| OBX-18 | Crash after claim before deliver: после lease expiry event reclаim'ится с новым token и attempt_count+1 |
| OBX-19 | Sink commits test-consumer side effect, crash before producer ACK: event delivered again, consumer side effect one row and one business effect using event ID dedup |
| OBX-20 | Multiple simultaneous polls with SKIP LOCKED progress, no unbounded wait on other worker's claim transaction (bounded concurrency test) |

## Gate D — failures and recovery

| ID | Обязательная проверка |
|---|---|
| OBX-21 | Retryable failure clears lease, last_error_code sanitized, next_attempt_at follows backoff 5/10/20s / cap; no payload/error message in DB/log |
| OBX-22 | Permanent failure → DEAD on first attempt, no further automatic claim |
| OBX-23 | Retryable attempt 12 → DEAD; attempt_count exactly 12; event not discarded |
| OBX-24 | Crash on 12th claim without ack/fail → after lease expiry reaper marks DEAD, no invisible permanent pending |
| OBX-25 | Stale/expired fail cannot reset newly published/dead state; retry does not corrupt event payload |
| OBX-26 | Disabled scheduler/no production adapter → 0 published despite pending events; enabled with no transport fails fast |
| OBX-27 | READ-only admin queries show pending, dead, oldest backlog; no PII/token/event payload in default application logs |

## Gate E — consistency and module boundaries

| ID | Обязательная проверка |
|---|---|
| OBX-28 | ArchUnit: infrastructure.outbox has no import/dependency on identity/org/customers/loyalty/billing/wallet; no newly introduced cycles |
| OBX-29 | No public POST/GET `/outbox`, `/events`, debug/publish/replay endpoints in prod. Customer SMS, Billing/Wallet/Loyalty API unaffected |
| OBX-30 | No leaking credentials, phone numbers, TOTP, staff session tokens in event payload/logs of test fixtures; transport error codes allowlisted |
| OBX-31 | All PR-001/PR-002 regression tests still pass; ProductionProfileGuard and staff bearer works, health readiness unchanged |
| OBX-32 | `./gradlew clean test bootJar` successful on JDK21/PostgreSQL17/Testcontainers, bootJar Start-Class correct; record counts and Git/CI status honestly |

## Test construction notes

- Тест business table `test_fixture_action` и test consumer/inbox table создаются **только через тестовый SQL** (например, в отдельной schema `outbox_test` внутри Testcontainers), не через production migration и не in-memory list.
- Для OBX-19 consumer делает transaction `INSERT processed_event(id) ON CONFLICT DO NOTHING` и **только при вставке** обновляет тестовый business counter в той же транзакции; имитировать crash после commit sink и до ACK.
- Для OBX-17/18 использовать короткие test lease и `await`/DB clock; не sleep как доказательство без проверки observed SQL transitions.
- Для OBX-20 контролировать с помощью PG locks/timeout, а не только параллельных Java callbacks.
- Для OBX-21 измерять интервалы по DB timestamps с допуском на elapsed tests; либо unit-test pure backoff policy отдельно + SQL интеграционная проверка сохраненного next_attempt_at.
- Для OBX-26 проверить Spring context с реальными conditional beans, а не только `enabled=false` String property.
- Не заявлять `exactly-once delivery`: тест показывает ровно один consumer **business effect** при повторной доставке благодаря dedup marker.

## Релизные критерии

- Каждая строка OBX-01…OBX-32 имеет доказательство: тест, файл+assertions, результат выполнения. Нет отдельного JUnit метода на каждый ID как формальной самоцели.
- Production schema V3 и её checksum не переписываются после применения; никакого `repair` как обхода несовпадения.
- Критические блокирующие: атомарность, корректность lease fencing, отсутствие ложного ACK, crash replay/dedup, тесты конкурентности, отключённый по умолчанию publisher.
- Отсутствие продового transport/consumer в PR-003 — **предусмотренный scope**, а не дефект. Установка production adapter и idempotent consumer — отдельные будущие PR.
