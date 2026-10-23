# PR-003 — порядок реализации Cursor (без проектирования)

## 003-A — Flyway V3 и JDBC writer

1. Скопировать SQL candidate без смысловых правок в `src/main/resources/db/migration/V3__infrastructure_outbox.sql`.
2. PostgreSQL17 Testcontainers: V1→V2→V3, FK/check/index, unique ID, repeat migration; не менять V1/V2.
3. Реализовать `OutboxWriter` (event payload, stable UUID, transaction enforcement, duplicate equality/conflict). Исключить новый DataSource/ORM.
4. OBX-01…11, interim `./gradlew test --tests ...` с реальным Docker.

**Gate:** атомарная вставка и идемпотентность проходят реальные DB tests до worker.

## 003-B — Claim/lease/fencing

1. Реализовать JDBC atomic `SKIP LOCKED` claim и возвращать immutable `ClaimedEvent` с owner/token.
2. Отдельные transaction methods: markPublished/fail/reaper.
3. Зафиксировать retry policy и enum ошибок. `pollOnce` вне DB TX.
4. OBX-12…18, 20…25. Проверить старый worker после reclaim.

**Gate:** concurrent claims, crash recovery, stale ACK/NACK и terminal exhausted без потери события.

## 003-C — SPI + worker + observability

1. Создать `OutboxTransport` SPI, только test fake sink в `src/test`.
2. Реализовать `pollOnce`: repair → claim commit → deliver outside transaction → ACK/fail CAS; safe logs.
3. Scheduler исключительно при explicit enable и наличии adapter; без adapter enabled=true fail fast.
4. No production transport/consumer, event HTTP endpoint, tenant PII payload. Metrics/read-only SQL.
5. OBX-19, 26…30. В том числе тест durable test consumer dedup.

**Gate:** crash-after-send replay не вызывает duplicate business effect у идемпотентного test consumer; default disabled.

## 003-D — regression/hardening

1. Архитектурные границы ArchUnit; документация config; runbook.
2. Полный прогон `./gradlew clean test bootJar` на PostgreSQL17.
3. Проверить Flyway history V1/V2/V3, bootJar Start-Class и охват OBX-01…32.
4. Отчитаться changed files, фактических тестах, сложных negative/concurrent cases, известных ограничениях (CI unknown; production transport intentionally absent).

**Gate:** готово к независимому read-only ревью Codex. Самостоятельно PR-004 НЕ начинать.

## Правила коммуникации

Cursor НЕ должен принимать новые архитектурные решения вместо архитектора; для существенных противоречий принести конкретную строку спецификации и доказательство. Мелкие сигнатуры/обработку SQLException можно уточнять в коде при сохранении semantics. Не добавлять инфраструктуру Kafka, JPA, event sourcing, API replay, production customer enrollment или Wallet.
