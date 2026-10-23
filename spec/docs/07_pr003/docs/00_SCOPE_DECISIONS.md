# PR-003 — границы и принятые технические решения

**Редакция:** 1.0, 21 октября 2026. **Владелец проекта:** ChatGPT (архитектура), Cursor (реализация), Codex (независимое ревью).

## Основание

1. ADR-0002 (ACCEPTED): одна PostgreSQL и **один** `infrastructure.outbox_event`; Infrastructure владеет схемой, retry, delivery lifecycle; бизнес-домены пишут через `OutboxWriter` в той же транзакции, что и изменение состояния.
2. ARCH-02/ARCH-03: бизнес-команды + Ledger + событие атомарны; внешние вызовы только после commit; минимум одна доставка, dedup event ID у конечного потребителя.
3. ERD-02 v1.0: семь Loyalty-таблиц остаются отдельно; Outbox не входит в семь. Кандидат ERD содержит базовые поля id, organization_id, aggregate_type, aggregate_id, event_type, payload, created_at, published_at, next_attempt_at, attempt_count.
4. Завершённые PR-001/002: V1 bootstrap, V2 Identity/Organizations/Customers/Audit; 66 тестов PASS по последнему локальному отчёту, независимое review PR-002 APPROVED. Не переписывать миграции.

## Новый инженерный дизайн PR-003 (не изменение продуктовых правил)

| ID | Решение | Мотив / ограничение |
|---|---|---|
| OB-01 | V3 создаёт ровно `infrastructure.outbox_event`, 3 индекса и trigger неизменяемости envelope; все поля базового ERD сохраняют назначение | Совместимость с ERD-02, без новых Loyalty-таблиц |
| OB-02 | Добавить `producer`, `schema_version`, `correlation_id`, `lease_owner`, `lease_token`, `lease_until`, `dead_at`, `last_error_code` | Безопасное конкурентное получение, диагностика и конечная обработка ошибок; это техническое расширение общей Outbox-модели |
| OB-03 | `OutboxWriter` требует caller-supplied **стабильный event UUID**; одинаковый ID+содержимое — no-op, разные данные под тем же ID — конфликт и rollback | Idempotency производителя, не терять конфликт |
| OB-04 | `OutboxWriter` работает только внутри уже активной **write**-транзакции; вне транзакции hard fail. Не открывать `REQUIRES_NEW` для записи | Атомарность события и доменной операции |
| OB-05 | Claim: `FOR UPDATE SKIP LOCKED` с отдельным коротким commit и lease; dispatch **после** commit claim и вне DB-транзакции | Несколько воркеров, без долгих DB locks во время внешней доставки |
| OB-06 | Ack/fail: compare-and-set по `lease_owner + lease_token` и valid lease; старый/просроченный воркер не обновляет строку | Fencing после lease expiry/reclaim |
| OB-07 | At-least-once delivery; конечный потребитель **обязан** быть идемпотентен по `event.id` | Exactly-once external side effects нельзя обещать одним Outbox |
| OB-08 | 12 попыток, exponential backoff 5s→15min; permanent failure / exhaustion → `dead_at`; no deletion | Не терять poison events и не заваливать внешний сервис |
| OB-09 | **Нет production transport adapter** в PR-003; scheduler по умолчанию отключён и требует явного enable + bean `OutboxTransport` | Не симулировать Wallet/Billing/Analytics/SMS и не отмечать несуществующую доставку как published |
| OB-10 | Producer payload — JSON object ≤ 64 KiB (UTF-8 canonical DB JSON представление при загрузке); запрет на PII/секреты через контракт и review, без фиктивного автоматического PII-классификатора | Безопасное, версионируемое событие |
| OB-11 | Нет HTTP API publish/replay; dead-letter обслуживается контролируемым operator-runbook, без автоматического requeue в PR-003 | Не добавлять администраторский обход авторизации |
| OB-12 | События в пределах одного aggregate не получают гарантии порядка доставок | SKIP LOCKED + retries могут менять порядок; будущий consumer должен учитывать версии/порядок там, где это нужно |

## Состав PR-003

**Включено:** V3; internal OutboxWriter; JDBC repository; выборка/lease/fencing; retry/dead state; OutboxTransport SPI; disabled-by-default worker с test transport; наблюдаемость через read-only SQL/metrics (без внешнего endpoint); изолированные PostgreSQL17/Testcontainers тесты; runbook; ArchUnit.

**НЕ включено:** реальные webhook, broker/Kafka/RabbitMQ, provider selection, SMS/Wallet/Billing adapters, Loyalty Engine DDL и API, отправка email, публикация PR-002 org events задним числом, публичный REST `POST /events`, отдельная inbox-таблица в production, очистка событий, реальные PII payload.

**Принцип:** подготовка инфраструктуры сама по себе не означает, что принятые PR-002 события были опубликованы. PR-004/следующие PR должны явно внедрять OutboxWriter в свои business transactions. Backfill событий из `approved_at` без отдельного решения запрещён.

## Технологии

Java 21, Spring Boot 4.1.1, Gradle Groovy DSL 9.4.1, Spring JDBC, PostgreSQL 17, Flyway, JUnit, Testcontainers, ArchUnit. Единственный Gradle project и существующий `dev.loyalty.platform` namespace. Не добавлять ORM, брокер, новую БД, внешний scheduler.
