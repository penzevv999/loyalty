# PR-003 — модель события и внутренние контракты

## 1. Данные

Одна таблица `infrastructure.outbox_event`. Источник истины по доставке — PostgreSQL. Нет отдельной production Inbox. ERD-02 описывает базовые поля; V3 добавляет метаданные аренды и диагностики, не меняя состав семи доменных Loyalty-сущностей.

| Поле | Обяз. | Семантика |
|---|---:|---|
| `id` UUID | да | Постоянный идентификатор **логического** события, назначает producer; неизменен при retry |
| `organization_id` UUID | нет | Scope tenant; `NULL` только для платформенных событий; не authorizer |
| `producer` text | да | Имя домена/модуля, например `loyalty` (PR-003 тестовый producer только в тестах) |
| `aggregate_type` text | да | Namespace агрегата, например `loyalty.operation` |
| `aggregate_id` UUID | да | Идентификатор объекта-источника |
| `event_type` text | да | Семантический тип, например `loyalty.operation.completed`, **без PII** |
| `schema_version` int | да | Версия контракта payload, >=1 |
| `payload` jsonb | да | Только JSON object, без секретов/PII, ≤64 KiB |
| `correlation_id` UUID | нет | Неконфиденциальная сквозная корреляция; это не Bearer/Idempotency key |
| `created_at` | да | DB timestamp, неизменен с момента вставки |
| `next_attempt_at` | да | Самое раннее время следующего claim |
| `attempt_count` | да | Количество **начатых** доставок (инкремент при claim, включая crash) |
| `lease_owner` | нет | Идентификатор worker instance (не credentials) |
| `lease_token` | нет | Случайный UUID fence для **каждого** claim |
| `lease_until` | нет | Lease expiry по DB clock |
| `published_at` | нет | Sink **подтвердил durable handoff**, не гарантия выполнения всех downstream-side effects |
| `dead_at` | нет | Терминально заблокировано до операторского восстановления |
| `last_error_code` | нет | Только фиксированный код категории, без stack trace/внешнего текста |

Пара `published_at` и `dead_at` взаимоисключающая. У terminal state нет живого lease. PostgreSQL-trigger запрещает `DELETE` и изменение event ID, tenant, producer, aggregate, type/version, payload, correlation и created_at; служебные lease/retry/ack поля обновляются. Участие в tenant scope проверяется producer-контрактом; Outbox не делает tenant ownership lookups в чужих таблицах.

## 2. Стандарт Java API

Разместить в `dev.loyalty.platform.infrastructure.outbox` с пакетами `api`, `jdbc`, `worker`, `config` (вместо этого допустимы package-private classes без лишних абстракций). Имена типов можно уточнять для компиляции, **семантику менять нельзя**.

```java
public interface OutboxWriter {
    // Only in caller's existing REQUIRED write transaction; returns same logical ID.
    UUID append(OutboxEventDraft draft);
}

public record OutboxEventDraft(
    UUID eventId,
    UUID organizationId,         // nullable for PLATFORM-level source only
    String producer,
    String aggregateType,
    UUID aggregateId,
    String eventType,
    int schemaVersion,
    JsonNode payload,
    UUID correlationId          // nullable
) {}

public interface OutboxTransport {
    // Normal return = DURABLE acceptance; throws for transient/permanent failures.
    void deliver(OutboxMessage message) throws OutboxDeliveryException;
}
```

`OutboxMessage`: immutable event ID, tenant/aggregate/type/version, object payload, correlation and createdAt. **Не** включать в потребительский message lease_token, worker id, password, HMAC phone, staff token, TOTP, exception trace. Внутренний `ClaimedEvent` отдельно содержит fencing metadata.

## 3. Producer idempotency

- Caller генерирует/определяет eventId **один раз на логическое бизнес-событие** и повторно использует на ретраях. PR-004 для операции Loyalty обязан привязать его к уже идемпотентной business operation, а не каждый раз `randomUUID()`.
- Вставка: `INSERT ... ON CONFLICT(id) DO NOTHING RETURNING id`. Если конфликт: прочитать строку, сравнить поля `organization_id`, `producer`, `aggregate_type`, `aggregate_id`, `event_type`, `schema_version`, `payload` как нормализованный JSON, `correlation_id`. Равны → вернуть существующий ID, не обновлять lease/state/time; отличаются → бросить `OutboxEventConflictException`, **rollback всей business transaction**.
- Не перезаписывать `published_at`, retry или payload при повторной публикации eventId. При параллельном одном eventId атомарная уникальность в PostgreSQL; оба запроса с разным содержимым не могут коммититься как одинаковая запись.
- Независимая бизнес-идемпотентность обязательна: eventId не заменяет `(organization_id, idempotency_scope, idempotency_key)` будущей Loyalty operation.

## 4. Transaction enforcement

`OutboxWriter.append()` вызывается внутри активной write-транзакции вызывающей бизнес-команды, использующей **тот же** DataSource/PlatformTransactionManager. Предварительно проверять `TransactionSynchronizationManager.isActualTransactionActive()`, а также `isCurrentTransactionReadOnly()`. Если нет write transaction — deterministic exception, **никакой автокоммитной вставки**. Не аннотировать writer `REQUIRES_NEW`, не создавать новый DataSource, не вызывать транспорт.

Пример будущей операции (это не задача реализации Loyalty в PR-003):

```text
BEGIN
  INSERT loyalty.operation / ledger entries
  outboxWriter.append(event with stable eventId)
COMMIT
```

В PR-003 доказать это на **тестовой** бизнес-таблице в Testcontainers, создаваемой только в тестовом контуре. Для неё нет production migration.

## 5. Event evolution / privacy

- События версионируются `schema_version`; расширение payload backward-compatible, breaking change увеличивает version.
- Потребители дедуплицируют по `event.id`, а бизнес-effects записывают атомарно с consume marker **на своей стороне**.
- Никогда не отправлять raw Customer phone, email, token, OTP, secret, encrypted PII/ciphertext, hashed phone, raw credentials, full stacktrace. Использовать opaque UUID и business deltas, раскрывая только необходимый объём.
- В будущем наличие Organization ID в Outbox **не** подтверждает право отправлять событие произвольному tenant consumer — adapter обязан разделять scope при маршрутизации.
- Сжатие, шифрование transport, retention и external event registry — будущие deployment/adapter решения; не изображать их реализованными в этом PR.
