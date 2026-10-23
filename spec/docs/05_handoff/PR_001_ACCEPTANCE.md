# PR-001 — Foundation Java backend: задача и Definition of Done

## Цель

Создать компилируемый **Java21/Spring Boot4.1.1/Gradle9.4.1** modular-monolith skeleton, который запускается с PostgreSQL17, применяет Flyway V1, возвращает корректный Actuator health, проверяется Testcontainers и работает в CI. **Ни одной бизнес-фичи в первом PR**.

## Добавить

- Gradle wrapper 9.4.1 и `build.gradle` / `settings.gradle` (Groovy DSL), `gradle.properties`, `.gitignore`;
- minimal Spring Boot bootstrap application в `dev.loyalty.platform.bootstrap` с `main`;
- `application.yml`, `application-local.yml`, `application-test.yml`, `application-prod.yml` с безопасными разными настройками; без секретов;
- `compose.yaml` (localhost PostgreSQL17), `.env.example`, `README.md` с командами;
- SQL `src/main/resources/db/migration/V1__bootstrap.sql`: `CREATE SCHEMA IF NOT EXISTS infrastructure;`;
- Actuator health + readiness/liveness; production guard;
- `FlywayHealthIT`, `ProductionProfileGuardTest`, `ModuleBoundaryTest` с содержательными assertion;
- CI workflow `./gradlew clean test` с JDK21, доступным Docker/Testcontainers;
- ADR-0001/0002 читаются и соблюдаются; фиксировать новые зависимости точно.

## Не делать

- Loyalty baseline DDL в PR-1, Identity/User/Customer/Organization таблицы, Outbox table, Wallet port/mock, API-01 business endpoints, POS integration, Billing.
- Сохранять пароль от DB в repo, открывать тестовую PostgreSQL наружу, отключать Flyway ради зелёного теста.
- Изменять уже принятые продуктовые правила или редактировать Testkit «чтобы прошёл» без анализа.

## Проверки (не имитации)

```bash
./gradlew --version
./gradlew clean test
./gradlew bootRun --args='--spring.profiles.active=local'
```

Критерии:
1. Чистая сборка без ручных зависимостей кроме Docker и JDK toolchain21; реальные версии выведены в лог.
2. Тестовый PostgreSQL17 поднят Testcontainers, выполняется Flyway V1, история SUCCESS; повтор миграции не меняет результат.
3. HTTP `/actuator/health` + `/actuator/health/liveness` + `/actuator/health/readiness` отвечают ожидаемо. Readiness DOWN без PostgreSQL в тесте.
4. При `SPRING_PROFILES_ACTIVE=prod,local` и `prod,test` процесс не запускается (security guard).
5. Тест ArchUnit реально проверяет минимум одно разрешенное и одно запрещенное направление зависимости (создать минимальные production fixtures либо корректно проверить правила по реальным bootstrap классам).
6. CI проходит с Docker; build-cache и generated reports не коммитятся; сравнить итоговый tree и выявить лишние файлы.

## Результат к показу

Список изменённых файлов, точный вывод `./gradlew clean test`, какие тесты реально прошли, health вывод, команды запуска, несоответствия/проблемы. Только после этого переходить к PR-002.
