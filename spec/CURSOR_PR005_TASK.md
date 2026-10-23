# Cursor task — PR-005 (implement only)

Роль: implementer. Архитектурный owner: ChatGPT. Сначала прочитай `spec/docs/09_pr005/README.md` и все документы этого комплекта. Также обязательны текущие `spec/AGENTS.md`, ERD-02 v1.0, `spec/docs/08_pr004/`, V4, существующие Java API PR002/PR003.

## Задача
Реализовать только внутреннее, неэкспонированное через REST Loyalty Core:
1. строгие typed rules reader + latest same-mode program resolver;
2. Tx/idempotency/account lock/gates;
3. POINTS purchase + FEFO + synchronous expiry + cashback;
4. STAMPS purchase + cycles + reward issue;
5. REWARD_ONLY redemption;
6. OutboxWriter внутри бизнес-транзакции и проверяемые read views;
7. acceptance LCR-01..48.

Порядок: 005-A → 005-B → 005-C → 005-D. Каждый шаг тестировать. Не создавать public controllers, mock production authorization, новые таблицы или V5. Не реализовывать CANCEL, долг, cross-mode switch, mixed purchases, program publishing, Billing/Wallet/SMS. Не выдавать partial implementation за готовый продукт.

Если V2 owner-module API или V3 `OutboxWriter` не позволяет обеспечить описанное поведение, остановись и верни issue архитектору с конкретными файлами/сценарием. Разрешена адаптация имён Java-классов к существующим правилам codebase, **без изменения semantics**. Новых runtime зависимостей — только с обоснованием.

**ВНИМАНИЕ: использовать только исправленный Handoff v2.0, не архив v1.** Перед Java-реализацией прочти `08_CORRECTIONS_AND_TRACEABILITY.md`, сверь Outbox lowercase types, DB-clock FEFO cutoff и порядок FK. Если уже начата реализация по v1, остановись и сначала выполни delta-review v1→v2.

## Обязательные доказательства
`./gradlew clean test bootJar` — PostgreSQL 17/Testcontainers; Flyway V1–V4 без изменений, history public. Показать методы/команды для каждого LCR; отдельные concurrency barrier-based tests (не только одновременный latch); assertions к счетам, лотам, версиям, журналу, Outbox, replay snapshot. Защитить от cross-tenant и inactive statuses; no REST.

Отчёт: diff/изменённые файлы, реализованные порты/команды, coverage LCR, тесты, failures/errors/skipped, Flyway/hash, доказательства гонок, отмеченные ограничения; затем остановись до Codex. PR-006 не начинай.
