# Loyalty platform

Инфраструктурный каркас PR-001 и доменный фундамент PR-002: Java 21, Spring Boot 4.1.1, Gradle 9.4.1, PostgreSQL 17, Flyway, Testcontainers. Loyalty, Wallet, Billing и SMS OTP в этом этапе не реализованы.

## Локальный запуск

Нужны Docker и JDK, на котором запускается Gradle 9.4.1. Компиляция и тесты идут toolchain Java 21: если JDK 21 нет локально, Gradle скачает его сам.

```bash
cp .env.example .env
docker compose up -d
set -a && source .env && set +a
./gradlew bootRun --args='--spring.profiles.active=local'
```

Проверка:

```bash
curl -sS http://127.0.0.1:8080/actuator/health
curl -sS http://127.0.0.1:8080/actuator/health/liveness
curl -sS http://127.0.0.1:8080/actuator/health/readiness
```

PostgreSQL слушает только `127.0.0.1:5432`. Пароль берётся из `.env`, файл `.env` не коммитится. Профиль `prod` не стартует вместе с `local` или `test`, с dev-credentials и с локальным паролем из `.env.example`.

Обычный запуск не создаёт Platform Admin. Одноразовый операторский bootstrap читает `APP_OPERATOR_BOOTSTRAP_USERNAME` и `APP_OPERATOR_BOOTSTRAP_PASSWORD` только из окружения:

```bash
APP_OPERATOR_BOOTSTRAP_USERNAME=... APP_OPERATOR_BOOTSTRAP_PASSWORD=... \
  ./gradlew operatorBootstrap --args='--spring.profiles.active=prod --app.operator.bootstrap-platform-admin=true'
```

После команды секреты нужно убрать из окружения. Первый вход всё равно требует TOTP и отдельный platform admin grant.

## Тесты

```bash
./gradlew clean test
```

## Миграции

`V1__bootstrap.sql` создаёт схему `infrastructure`. `V2__identity_organizations_customers.sql` добавляет staff identity, organizations, customers и append-only `infrastructure.audit_event`. Таблицы Loyalty, Wallet, Billing и Outbox не создаются.
