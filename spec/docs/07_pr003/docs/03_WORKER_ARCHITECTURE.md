# PR-003 — реализация worker, конфигурация, наблюдаемость

## 1. Компоненты и направления зависимостей

```text
Business domain (будущие PR)
    └── OutboxWriter API --------------> JdbcOutboxWriter ----> PostgreSQL (same caller TX)

OutboxPoller (disabled by default)
    ├── JdbcOutboxRepository (short claim/ack/fail TX)
    └── OutboxTransport SPI (external call, OUTSIDE TX)
          └── adapter (NONE in production PR-003; fake in integration tests only)
```

`infrastructure.outbox` не зависит от `identity.application`, `organizations.application`, `customers.application`, `loyalty`, Spring MVC controllers, Wallet или providers. Infrastructure Audit и Outbox — разные концепции: Audit append-only факт admin/security, Outbox — доставляемое событие с меняющимся состоянием. Не добавлять Outbox в `infrastructure.audit_event`.

## 2. Транзакционные границы

- **Producer**: существующая `@Transactional` write transaction, writer делает JDBC INSERT в том же thread/transaction; no commits внутри writer.
- **Claim**: отдельная короткая write-транзакция через `TransactionTemplate` или внешний proxied service; `pollOnce` НЕ `@Transactional`. `FOR UPDATE SKIP LOCKED`, mark lease, commit.
- **Transport**: после claim commit, без активной DB-транзакции. Проверить тестом `TransactionSynchronizationManager.isActualTransactionActive() == false` на пути adapter invocation.
- **ACK / failure / reaper**: отдельные короткие транзакции через надлежащий Spring bean/TransactionTemplate. Не допускать self-invocation bypass @Transactional.
- Каждый tenant/event обрабатывается отдельно; ошибка одного события не должна оставлять locks / препятствовать остальным.

## 3. Worker API

Желательный design без публичного API:

```java
public interface OutboxDispatchService {
    PollResult pollOnce(); // one bounded batch, for scheduler and integration tests
}

public record PollResult(
    int claimed,
    int published,
    int retryScheduled,
    int dead,
    int staleAckOrNack
) {}
```

`OutboxTransport.deliver()` возвращается **только после прочного принятия** у получателя/брокера. В PR-003 такого production transport нет. Unit mocks не могут доказывать durable downstream delivery: в Testcontainers использовать **тестовый** PostgreSQL sink с уникальным eventId и бизнес-эффектом в одной транзакции.

## 4. Конфигурация и безопасность включения

`app.outbox.*` (namespace можно реализовать в `@ConfigurationProperties` с теми же default):

| Property | Default | Ограничение |
|---|---:|---|
| `dispatch.enabled` | `false` | Без явного transport bean работа scheduler запрещена; enabled without transport → fail fast, не fake success |
| `dispatch.batch-size` | `20` | 1–50 |
| `dispatch.poll-interval` | `PT2S` | >= 500 ms; background scheduling only if enabled |
| `dispatch.lease-duration` | `PT30S` | >= 5 s in production; tests may override to 0.3–1 s |
| `dispatch.transport-timeout` | `PT10S` | >0 and `< lease-duration`; only validation in PR-003, actual adapter enforces own timeout later |
| `dispatch.max-attempts` | `12` | 1–100, DB state compatible |
| `dispatch.retry-base` | `PT5S` | >0 |
| `dispatch.retry-cap` | `PT15M` | >=base |
| `dispatch.worker-id` | random instance UUID / `hostname-UUID` | new ID per running process, <=100 chars, no secrets |

Use real `Clock` only for non-authoritative logs/test helpers; *lease time and due time* must come from PostgreSQL. Do not embed `localhost`, test brokers or fake credentials in production config. No `permitAll` REST endpoint for outbox commands.

Test profiles can instantiate `OutboxDispatchService` with fake sink directly even if scheduler disabled; test-only config must be under `src/test` and never included in `bootJar`.

**Fail safe:** `dispatch.enabled=false` + no transport → append works, published_at remains NULL until a real transport adapter is installed in a future PR. Outbox backlog growth is expected; stage-only readiness is not evidence of an available consumer.

## 5. Fault handling

- `RetryableDeliveryException` → retry (bounded exponential) up to 12 attempts, then DEAD; `PermanentDeliveryException` → immediate DEAD.
- Unexpected exception thrown by adapter: classify as retryable by default, log exception class and event ID only; never raw message/payload/headers. Preserve original business transaction (already committed).
- If post-delivery ack transaction fails, do not `ack` blindly; expired lease allows duplicate on retry. This is correct at-least-once behavior.
- A stale worker must not reset a newly claimed event or clear another worker's error.
- If repo returns invalid JSON payload or unsupported schema version, mark via `PermanentDeliveryException` only when adapter specifically rejects; no arbitrary silent skip.
- Delivery should not block indefinitely; adapter timeout < lease as explicit contract.

## 6. Metrics and ops inspection

In PR-003 expose internal Micrometer counters/gauges if Actuator/Micrometer already available; do not introduce monitoring backend.

Counters: `outbox.claimed`, `outbox.published`, `outbox.retry`, `outbox.dead`, `outbox.stale_ack`, `outbox.delivery_error`.

Operational SQL read-only queries:

```sql
SELECT count(*) FILTER (WHERE published_at IS NULL AND dead_at IS NULL) AS pending,
       count(*) FILTER (WHERE published_at IS NOT NULL) AS published,
       count(*) FILTER (WHERE dead_at IS NOT NULL) AS dead
FROM infrastructure.outbox_event;

SELECT min(created_at) AS oldest_pending_created_at
FROM infrastructure.outbox_event
WHERE published_at IS NULL AND dead_at IS NULL;

SELECT id, producer, event_type, attempt_count, next_attempt_at, lease_until,
       last_error_code, created_at
FROM infrastructure.outbox_event
WHERE dead_at IS NOT NULL
ORDER BY dead_at DESC
LIMIT 50;
```

No select payload for default ops dashboard. Never log event JSON, Customer phone, session token, or exception messages with possible user data. Do not assert current SLA on backlog: thresholds and paging channel defined with deployment.

## 7. Multi-node behavior

`SKIP LOCKED` serializes claims across instances in one PostgreSQL without coordinator. Atomic claim + lease ensures at most one **currently valid** lease per event; not exactly-once delivery because older workers may still be executing external calls after their lease expired. The fencing token protects **database ACK/FAIL**, not external side effects. Each downstream implementation must be idempotent using stable eventId.
