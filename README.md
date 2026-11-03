# Loyalty platform

Модульный монолит для карт лояльности кофеен: Java 21, Spring Boot 4.1.1, Gradle 9.4.1, PostgreSQL 17, Flyway, Testcontainers, Spring MVC и Thymeleaf. Клиентский канал текущего MVP — Web/PWA. Apple, Google и Huawei Wallet отложены.

Сейчас в коде есть identity и organization, loyalty core (баллы, штампы, награды), read-only Web Card, регистрация клиента без SMS OTP, клиентская сессия и одноразовый QR для идентификации на кассе. QR не проводит покупку и не меняет баланс. Доверие к покупке (D-02) не принято. SMS OTP и Billing не подключены.

## Где что лежит

| | |
| --- | --- |
| QR | `dev.loyalty.platform.customerqr`, `POST /card/qr`, `POST /staff/qr/verify`, `POST /staff/qr/scan`, `GET /staff/qr` |
| Карта и регистрация | `dev.loyalty.platform.webcard`, `dev.loyalty.platform.customer` |
| Сотрудник | `dev.loyalty.platform.identity`, браузер: `dev.loyalty.platform.staffbrowser` |
| Loyalty core | `dev.loyalty.platform.loyalty` |
| Архитектура QR | [docs/architecture/customer-qr.md](docs/architecture/customer-qr.md) |
| Рабочее место бариста | [docs/architecture/staff-browser.md](docs/architecture/staff-browser.md) |
| API | [docs/api/customer-qr.md](docs/api/customer-qr.md), [docs/api/staff-browser.md](docs/api/staff-browser.md) |
| Таблицы | [V7](docs/data/customer-qr.md), [V8](docs/data/staff-browser.md) |
| ADR | [ADR-0003](spec/docs/adr/ADR-0003-opaque-short-lived-one-time-customer-qr.md), [ADR-0004](spec/docs/adr/ADR-0004-staff-browser-session.md) |
| Очистка старых QR | [runbook](docs/operations/customer-qr-retention.runbook.sql) |
| Исторические пакеты | `spec/`. Handoff PR-005: [spec/README_PR005.md](spec/README_PR005.md) |

QR связан с `CustomerSession` (кто показывает карту), `StaffSession` и назначением `BARISTA` (кто сканирует). `HolderProofVerifier` к этому пути не подключён и в production остаётся закрытым.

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

## QR локально

Флаги по умолчанию выключены. Для пилота на профиле `local` их можно включить дополнительным YAML, не меняя JAR:

```yaml
loyalty:
  customer:
    qr:
      enabled: true
      ttl: PT60S
  staff:
    qr-scan:
      enabled: true
    browser:
      enabled: true
      cookie-secure: false
```

Тексты карты, сканера и входа бариста перекрываются YAML (`loyalty.web-card.ui`, `loyalty.staff.qr-scan.ui`, `loyalty.staff.browser.ui`). Примеры полей: `web-card-ui.example.yml`, `staff-browser-ui.example.yml`. На HTTPS оставьте `loyalty.staff.browser.cookie-secure: true`.

Клиент после регистрации открывает `/card`. Если membership активна, страница сама запрашивает PNG. Срок кода — минимум из настроенного TTL и конца `CustomerSession`. Пока сессия длиннее TTL, страница обновляет код через `X-QR-Refresh-After-Seconds`. Если сессия кончается раньше, обновления в ту же сессию нет. `FROZEN` и синтетический demo subject код не получают.

## Рабочее место бариста

Флаг `loyalty.staff.browser.enabled` по умолчанию выключен. Для локального пилота включите его вместе со scanner и customer QR. На HTTP нужен `cookie-secure: false`, иначе браузер не сохранит `__Host-` cookie.

Первый пароль задаёт существующий `POST /v1/staff/accounts`. Роль `BARISTA` и точку выдаёт администратор организации через приглашение. Пароль передаётся сотруднику вне логов и вне репозитория. Смена пароля: `POST /v1/organizations/{organizationId}/staff/{staffUserId}/password` с Bearer-сессией администратора и `X-Admin-Grant`. Она разрешена, только если действующие права этой учётной записи не выходят за данную организацию. Сброса по телефону нет.

Дальше сотрудник открывает `http://127.0.0.1:8080/staff/login`, попадает в `/staff/workspace`, выбирает точку, если их несколько, и открывает `/staff/qr`. Сканер использует точку, сохранённую в browser-сессии, и отправляет QR cookie-запросом `POST /staff/qr/scan`. Bearer в браузер подставлять не нужно. `POST /staff/qr/verify` для API-клиентов остаётся с заголовком `Authorization` и принимает `locationId` от клиента.

Выход — кнопка на странице смены. Через 30 минут без запросов или через 8 часов сессия кончается, и вход нужен снова.

Камера работает в secure context. Если браузер не умеет `BarcodeDetector`, используется локальный jsQR. Поле на странице принимает код с аппаратного сканера.

## Тесты

```bash
./gradlew clean test bootJar
```

Интеграция QR: `dev.loyalty.platform.webcard.CustomerQrIT`. Браузерный вход бариста: `dev.loyalty.platform.webcard.StaffBrowserIT`. Оба идут на PostgreSQL 17. Физическая камера и телефон этим набором не подтверждаются.

## Миграции

`V1` — схема `infrastructure`. `V2` — staff, organizations, customers. `V3` — outbox. `V4` — loyalty. `V5` — membership credential и member context. `V6` — регистрация и клиентская сессия. `V7` — `customers.customer_qr_presentation`. `V8` — метаданные браузерной `StaffSession`. Исторические файлы V1–V7 не переписываются.

## До пилота

- Включить customer QR, staff scanner и, когда пилот готов к браузерному входу, `loyalty.staff.browser.enabled`. В production demo subject по-прежнему запрещён.
- На HTTPS держать `loyalty.staff.browser.cookie-secure: true`.
- Запускать [runbook очистки](docs/operations/customer-qr-retention.runbook.sql), пока нет scheduled job.
- Не считать QR или вход бариста разрешением на начисление или списание. D-02 открыт.
