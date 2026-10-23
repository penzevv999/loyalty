# PR-005 — Headless Loyalty Core · Handoff v2.0

**Статус документа:** исправленный архитектурный пакет; **не код приложения**, не production acceptance. Дата 21.10.2026.

## Решение о границах
PR-005 реализует **без публичного HTTP API** безопасное базовое ядро для двух механик: POINTS purchase (FEFO, cashback, synchronous expiry) и STAMPS purchase (циклы, выдача наград), REWARD_ONLY redeem, transactional idempotency, Outbox. Последующие трудные сценарии (полные отмены, долги и причинные компенсации, переключение POINTS↔STAMPS, смешанные покупки, Billing/Wallet/SMS) выделены из PR-005 и **не должны неявно поддерживаться**.

Такое разбиение сознательно: V4 создаёт синхронные проекции, но не доказывает причинный reducer для поздних отмен. До отдельного принятого финансового алгоритма их реализация недопустима. PR-005 **не означает готовность Loyalty Engine для публичного MVP**.

## Источники, по приоритету
1. Утверждённые бизнес-правила ТЗ v0.10 и принятые архитектурные инварианты PR-001—PR-004.
2. Реальная неизменяемая Flyway V4 и ERD-02 v1.0.
3. ARCH-03 v0.1 — инженерный черновик, использовать как контекст, а не как автоматически утверждённые новые правила.
4. API-01 v0.1 — проект будущего публичного API, **не реализация в PR-005**.

## Проверенная ревизия v2.0
Сняты несовместимости V3/V4: PascalCase Outbox identifiers заменены допустимыми lowercase; FEFO cutoff привязан к DB clock после lock, а не к началу транзакции; FK-safe порядок Operation→Lot/Reward→Ledger описан явно; replay от persisted JSONB, не от исходных байтов. Добавлены целевые acceptance assertions и граница размера штампной покупки. Полный журнал — `spec/docs/09_pr005/docs/08_CORRECTIONS_AND_TRACEABILITY.md`.

## Содержимое
- `CURSOR_PR005_TASK.md` — готовое задание на реализацию.
- `spec/docs/09_pr005/docs/00_SCOPE_DECISIONS.md` — принятые инженерные решения, исключения.
- `01_CONTRACTS_AND_RULES.md` — точные internal API и JSON rules.
- `02_TRANSACTIONS_AND_IDEMPOTENCY.md` — транзакционный алгоритм, блокировки, replay.
- `03_POINTS_ALGORITHM.md` — POINTS, FEFO, expiry, денежная арифметика.
- `04_STAMPS_REWARDS.md` — STAMPS, циклы, награды, погашение.
- `05_SECURITY_INTEGRATION.md` — актуальные проверки статусов, границы будущего Billing.
- `06_ACCEPTANCE_MATRIX.md` — LCR-01..LCR-48.
- `07_IMPLEMENTATION_GATES.md` — этапы, количественные критерии, запреты.
- `08_CORRECTIONS_AND_TRACEABILITY.md` — аудит совместимости V2/V3/V4 и изменения v2.
- `CODEX_REVIEW_PR005.md` — независимый review scope.
- `spec/docs/09_pr005/contracts/loyalty-rules-v1.schema.json` — правила программ.
- `spec/docs/09_pr005/diagrams/transaction.mmd` — поток исполнения.
- `spec/docs/09_pr005/checks/validate_package.py` — локальная структурная проверка handoff.

## Передача
Распаковать в корень репозитория. **Не заменять** действующий `spec/AGENTS.md`; это приложение сопровождается файлом `spec/docs/09_pr005/AGENT_ADDENDUM.md`. Cursor проверяет реальный код/пакеты существующих PR перед реализацией. Если внутренние PR002/PR003 Java API отличаются от описанных контрактов, Cursor **останавливается и сообщает точное отличие**, не перепроектирует.

После реализации: `./gradlew clean test bootJar` на PostgreSQL 17/Testcontainers, отчёт по всем LCR, независимое READ-ONLY ревью Codex и только затем приёмка ChatGPT.
