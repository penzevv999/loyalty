# CODEX — Independent READ-ONLY Review PR-003

## Роль

Principal Java / Spring Boot Security Engineer + PostgreSQL concurrency reviewer. Независимо сравни PR-003 implementation с проектом `spec/docs/07_pr003/`. Не исправляй код. Отчёт на русском.

## Preflight

- Не доверяй Cursor build report без исполнения/изучения XML; Docker/Gradle sandbox restrictions ≠ app bugs.
- Проверить V1/V2 checksum unchanged, runtime V3 matches candidate, отсутствие Loyalty/Billing/Wallet таблиц.
- Проверить отсутствие JPA, внешнего broker, публичного Outbox HTTP, production fake sink.

## Gates

1. **Atomicity:** writer в caller TX, rollback обеих записей; неотложенный commit и отсутствие внешних вызовов при открытом business transaction. Проверить `@Transactional`/TransactionTemplate и self-invocation ошибки.
2. **Producer dedup:** same UUID+identical full event no-op; same UUID+different fields/payload must fail and rollback. Concurrent UUID conflict. Не использовать `ON CONFLICT DO NOTHING` без сравнения.
3. **Worker acquisition:** actual `SKIP LOCKED`, 2+ worker instances, no duplicate valid lease. SELECT+UPDATE внутри одной транзакции, commit до `transport.deliver`.
4. **Fencing:** old worker cannot ack/nack after lease expiry/reclaim; CAS checks exact owner/token and lease expiry; late ack not counted success.
5. **Crash replay:** crash after claim, and after consumer side effect/before ACK, redeliver same eventId; test consumer exactly one business effect by its own dedup.
6. **Retries/DEAD:** backoff calculation and 12th expiry reaper; no permanently invisible pending. Permanent errors terminal; no silent loss/deletion.
7. **Security:** payload contains no credentials/PII; fake transport not in bootJar; disabled worker never marks events published; no unsafe public replay endpoint. No raw exception string persisted.
8. **Operational correctness:** DB-clock consistency, leases timeouts, future/terminal events not claimable, observability and tenant scope of delivery envelope.
9. **Full regression:** OBX-01..32 mapped to assertions, `./gradlew clean test bootJar` on JDK21/Postgres17, Flyway V1/V2/V3 success, BootJar Start-Class, PR-001/002 suites.

## Verdict format

`APPROVED / APPROVED WITH COMMENTS / CHANGES REQUIRED / NOT VERIFIED`, evidence matrix OBX-01..32 (group when one test covers several), exact file+line for defects, reproduction, severity, separately **runtime verified** vs **static** vs **Cursor-reported**. Do not reopen unrelated PR-001/002 issues without reproduced regression.

**Stop after report. PR-004 must not be started.**
