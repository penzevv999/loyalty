# История фактически выполненных PostgreSQL тестов

**Источник результатов:** полные логи, присланные пользователем в этот разговор после запуска тестовых комплектов на локальном Mac с Docker PostgreSQL 17. Комплект не содержит доказательства выполнения тестов в окружении Codex; воспроизвести заново.

| Комплект | Команда внутри директории | Сообщенный результат |
| --- | --- | --- |
| v0.3 | `bash run-tests.sh` | `PASS: SQL smoke checks + 2-worker spend check.` |
| v0.4 | `bash run-advanced-tests.sh` | `PASS: 7 advanced PostgreSQL scenarios (v0.3 DDL)` |
| v0.5 | `bash run-final-tests.sh` | `PASS: FIN-01..FIN-05 verified on PostgreSQL 17 (test-only business algorithms).` |

Ключевые сценарии: ограничения, append-only ledger, FEFO, expirations, долговые компенсации, изменения threshold, revocation/redeem reward, concurrency, rollback account/lot/ledger/outbox, межорганизационные FK, имитация idempotency.

**Оговорка:** SQL-процедуры v0.4/v0.5 — **тестовые бизнес-алгоритмы**, а FIN-04 включает имитацию replay; это не Java Spring Boot реализация и не HTTP e2e. Успех противодействия retry на HTTP и полной causal debt model необходимо воспроизвести в Java + Testcontainers. Внутренние ROLLBACK тестовых фикстур были намеренными.

## Локальный повтор

```bash
cd tests/postgresql/v0_3 && bash run-tests.sh
cd ../v0_4 && bash run-advanced-tests.sh
cd ../v0_5 && bash run-final-tests.sh
```

Каждый набор запускает тесты на собственной временной БД; по умолчанию Docker PostgreSQL контейнер остается запущенным. Для остановки контейнера: из одной директории с compose `docker compose down`. `docker compose down -v` **удаляет тестовый volume** — использовать только при осознанной очистке и только в тестовом проекте. Перед первым запуском проверить README каждой версии и версию Docker Compose.
