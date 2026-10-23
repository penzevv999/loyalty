# PR-003 — жизненный цикл, конкурентность, SQL-алгоритмы

## 1. Логическое состояние (вычисляется по колонкам)

| State | Предикат |
|---|---|
| READY | published_at IS NULL AND dead_at IS NULL AND (lease_until IS NULL OR lease_until <= DB_NOW) AND next_attempt_at <= DB_NOW AND attempt_count < MAX_ATTEMPTS |
| LEASED | published_at IS NULL AND dead_at IS NULL AND lease_token IS NOT NULL AND lease_until > DB_NOW |
| RETRY_WAIT | published_at/dead_at IS NULL, lease отсутствует, next_attempt_at > DB_NOW |
| PUBLISHED | published_at IS NOT NULL, dead_at IS NULL, lease отсутствует |
| DEAD | dead_at IS NOT NULL, published_at IS NULL, lease отсутствует |

Протухший lease без терминального статуса возвращается READY, если attempt_count < MAX_ATTEMPTS. После максимальной попытки истёкшая lease должна быть переведена в DEAD даже если воркер погиб, см. reaper.

## 2. Claim batch (transaction #1)

`claimBatch(limit, workerId, leaseDuration)` в **отдельной короткой** write-транзакции. Размер batch 1–50, default 20; lease default 30 s; max attempts 12. Timestamp lease определяет PostgreSQL (`clock_timestamp()`), а не часы JVM. Пример логики:

```sql
WITH picked AS (
    SELECT id
    FROM infrastructure.outbox_event
    WHERE published_at IS NULL
      AND dead_at IS NULL
      AND attempt_count < :max_attempts
      AND next_attempt_at <= clock_timestamp()
      AND (lease_until IS NULL OR lease_until <= clock_timestamp())
    ORDER BY next_attempt_at, created_at, id
    LIMIT :batch_size
    FOR UPDATE SKIP LOCKED
)
UPDATE infrastructure.outbox_event AS e
SET lease_owner = :worker_id,
    lease_token = gen_random_uuid(),
    lease_until = clock_timestamp() + (:lease_ms * interval '1 millisecond'),
    attempt_count = e.attempt_count + 1
FROM picked
WHERE e.id = picked.id
RETURNING e.*;
```

Это шаблон для реализации с bind parameters; в Java используй JDBC parameters, а не SQL string interpolation. **Claim commit завершается до вызова `OutboxTransport.deliver`**. Worker никогда не удерживает row lock во время внешнего transport.

## 3. Ack success (transaction #2)

После успешного durable accept sink, только fencing CAS:

```sql
UPDATE infrastructure.outbox_event
SET published_at = clock_timestamp(),
    lease_owner = NULL, lease_token = NULL, lease_until = NULL,
    last_error_code = NULL
WHERE id = :event_id
  AND lease_owner = :worker_id AND lease_token = :lease_token
  AND lease_until > clock_timestamp()
  AND published_at IS NULL AND dead_at IS NULL;
```

Если update count=0 → stale/expired/duplicate acknowledgement: **никакого вторичного обновления без token**, metrics fenced_ack; не считать published. Поздний ACK не может испортить новый claim.

## 4. Nack failure (transaction #2)

`RetryableDeliveryException` при `attempt_count < 12`: clear lease, set `last_error_code='DELIVERY_RETRYABLE'`, `next_attempt_at=DB_NOW + backoff(attempt_count)`.

`PermanentDeliveryException` либо `attempt_count >= 12`: clear lease, set `dead_at=DB_NOW`, `last_error_code='DELIVERY_PERMANENT'` / `'RETRY_EXHAUSTED'`.

Любое изменение **только CAS по eventId+workerId+leaseToken+unexpired lease+not finished**, аналогично ack. Не записывать exception message, URL, PII или payload в `last_error_code`. Не делать лог retryable exception с `Throwable.toString()` если он может содержать секрет.

Retry backoff: `min(5s * 2^(attempt_count-1), 15min)`. `attempt_count` начинается с 1 при первом claim; 1-я неудача → 5s; 2-я → 10s; 3-я → 20s; ...; cap 15min. Для тестов параметры могут быть 100ms и 1s через test config; реальный default должен оставаться документированным. Арифметика без overflow (`Math.min` до умножения или bounded exponent). Не продвигать `next_attempt_at` на retry при невалидной/чужой lease.

## 5. Reaper / recovery после crash

В каждом `pollOnce` сначала выполненный в короткой write-транзакции repair expired MAX_ATTEMPTS:

```sql
UPDATE infrastructure.outbox_event
SET dead_at = clock_timestamp(),
    lease_owner = NULL, lease_token = NULL, lease_until = NULL,
    last_error_code = 'LEASE_EXPIRED_MAX_ATTEMPTS'
WHERE published_at IS NULL AND dead_at IS NULL
  AND attempt_count >= :max_attempts
  AND (lease_until IS NULL OR lease_until <= clock_timestamp());
```

Этот же reaper обрабатывает corner-case `attempt_count >= max` + **no lease** + unfinished: немедленно переводит в DEAD. Не оставлять невидимый вечный PENDING и не делать `DELETE`.

После crash worker без ACK ранее claimed событие возвращается READY только после истечения lease. Если транспорт доставил событие перед падением, следующая доставка будет повтором — downstream обязан dedup event ID.

## 6. Reconciliation / operator control

- DEAD остаётся в таблице, backlog виден по SQL/метрикам и операторскому runbook. Не делать автоматический replay DEAD.
- PR-003 не содержит HTTP requeue, public admin shell и самодельную подмену Platform Admin grant. Возврат DEAD → READY только через контролируемую ручную процедуру с audit, установленной политикой доступа к prod DB и явным eventId; см. `04_OPERATIONS.md`.
- Если transport долго работает, lease может истечь. Максимальное время доставки и timeout transport **должно быть меньше lease** (например, 10s timeout при 30s lease). Продление lease не требуется в этом PR; если в будущем понадобится, нужна CAS renewal тем же token.
- Несколько claims разных событий могут завершиться не в первоначальном порядке — aggregate ordering не гарантирован.

## 7. Сбойные окна (должны покрываться тестами)

1. DB business commit rejected → Outbox row absent.
2. Outbox insert rejected → Business row absent.
3. Crash after claim commit, before deliver → after lease expiry event reclaimed.
4. Sink committed, worker crash before ack → event re-delivered with SAME eventId; simulated consumer dedup prevents duplicate side effect.
5. Worker A slow, lease expired, worker B reclaimed → A's old ACK/NACK update count=0; B alone can mark state.
6. Repeated failures → exact backoff progression, at most 12 attempts → DEAD.
7. Permanent error → DEAD on first attempt.
8. Crash on 12th lease → reaper marks DEAD and does not strand event forever.
9. Two worker claims concurrently → each distinct event owned by at most one valid lease at a time.
10. Sink not configured → NO dispatch and no published state changes.
