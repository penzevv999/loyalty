# PR-002 — границы и решения

## Источники и приоритет

Выше всего: `spec/docs/01_requirements/TZ_MVP_Loyalty_SaaS_Coffee_RU_v0_10_2026-10-20.md`, `spec/docs/05_handoff/DECISIONS_ADOPTED.md`, ADR-0001/0002, PR-001 реализация. Этот пакет — **новое самостоятельное техническое проектирование, выполненное по поручению владельца продукта**, но не замена его бизнес-решений.

## Бизнес-инварианты (из утверждённых документов)

- ADM-01–03: ручное одобрение Organization, минимальная проверка ИНН/бизнеса/контакта, **дубликаты ИНН возможны**.
- ADM-04–05: один Staff User участвует в нескольких организациях и ролях, Barista назначается на точки.
- ADM-07–09: одноразовая ссылка приглашения **24 часа**, ручная передача, принимать может **любой аутентифицированный пользователь**, отзыв до принятия.
- ADM-10–13: управление ролями, запрет удаления последнего активного администратора, архивная Location отключает Barista assignments без авто-восстановления.
- SEC-01–03: минимум PII бариста, обязательное MFA при admin-действиях и при повышении из Barista, ограниченный JIT-поддержки (JIT не в PR-002).
- PRIV-01–03: Membership привязан к организации, при выходе заморожен, исторические начисления не аннулируются, будущая деидентификация по закону.
- Customer глобален, телефон подтверждается **SMS OTP**, восстановление/смена номера требуют OTP; никакого обхода при outage.
- ARCH-01/02, BOOT-01..05: Java21, Spring Boot4.1.1, Gradle9.4.1 Groovy, PostgreSQL17, одна БД, Flyway, инфраструктура владеет будущим Outbox; Wallet последним.

## Явные инженерные решения PR-002 (новые, принимаются для реализации)

| ID | Решение | Почему/граница |
|---|---|---|
| ID-02-01 | **Staff auth:** отдельный глобальный `username` + пароль BCrypt(12); не email/phone-login | Приглашение через вручную пересылаемую ссылку не требует email/SMS-провайдера. `username` — только логин сотрудника; не идентификатор Customer |
| ID-02-02 | Opaque access bearer token, 256 бит CSPRNG; SHA-256 токена в БД, TTL 8 часов, без refresh tokens в PR-002 | Простой явный отзыв по БД на каждом запросе; ротацию/refresh вводить позже при необходимости |
| ID-02-03 | TOTP RFC6238, AES-256-GCM encrypted secret, отдельный `adminGrant` TTL 10 минут, привязка к сессии и scope | Повышение прав не возникает автоматически после логина бариста; `X-Admin-Grant` необходим на privileged endpoint |
| ID-02-04 | `app_user` сотрудников **не** равен `customers.customer` покупателей; отдельные учетные пространства и auth-пути | Предотвращает смешение глобальной customer identity и админской авторизации |
| ORG-02-01 | `organization.approval_status`: SUBMITTED / APPROVED / REJECTED / SUSPENDED; `approved_at` первоначального одобрения неизменен | Ручное одобрение не означает paid/operational; TRIAL начнется позднее через Billing |
| ORG-02-02 | `location.lifecycle_status`: NEW / ACTIVE / ARCHIVED, новая и восстановленная точка = NEW; **PR-002 не может устанавливать ACTIVE** | Оплата/GRACE/BILL-06-35 принадлежат Billing; не обещаем работу до оплаты |
| ORG-02-03 | Роли в явной join-table: ADMIN/BARISTA; назначение точки требует активную BARISTA-роль | Поддержка нескольких ролей/организаций; tenant FK |
| ORG-02-04 | Приглашение несёт **одну роль + одну Location при BARISTA**; несколько Locations выдаются отдельными назначениями после принятия | Уменьшает сложность одноразового токена при сохранении права назначить много точек |
| CUST-02-01 | Customer-phone проектируется как encrypted ciphertext + keyed HMAC lookup с уникальностью; E.164; отсутствие plain phone в таблице | Phone — ПДн; ключи из окружения, юридическое основание и SMS OTP перед production |
| CUST-02-02 | `customers.membership` имеет `(organization_id, customer_id)` unique; `ACTIVE/FROZEN`; связь с Loyalty — по `(organization_id,membership_id)` | Позволяет подключить ERD-02 без изменения семи таблиц и хранить frozen накопления |
| SEC-02-01 | Без `AdminGrant` даже авторизованный admin-user не вызывает admin endpoints; platform admin выделен отдельно | Защита от случайной эскалации роли в смешанных ролях |
| SEC-02-02 | В PR-002 **нет REST-метода записи `Customer`/`Membership`**: только SQL-schema и изолированный порт для будущего SMS-verified provisioning | Невозможно обойти обязательный SMS OTP; тестовые фикстуры не становятся публичным API |
| AUD-02-01 | append-only `infrastructure.audit_event` для security/roles/org changes, без PII/secret payload; добавляется в миграции V2 | ADM-19 требует аудит до операций admin; это **не** общая Outbox-таблица |

## Scope реализации PR-002

**Включено:** migration V2, JPA-free JDBC repositories и транзакционные services для staff registration/login/logout/TOTP/step-up, org application/review/locations/invitations/roles/assignments, read-only Customer/Membership ports + tenant checks, структурированный audit, REST-контроллеры по `04_API.md`, security filters, интеграционные и отрицательные тесты.

**Не входит:** SMS API/send/OTP confirmation; customer create/join/recovery/change phone; Wallet/pass/token; Loyalty ledger/purchases; Subscription/Location paid activation; полноценный JIT support; Outbox table; email delivery/invite delivery; docs exports; Analytics; production PII deletion; real-world legal claims.

## Организация работ внутри PR-002

1. **002-A:** миграция V2 + Flyway Testcontainers + репозитории/tenant FK + audits.
2. **002-B:** staff registration/login/session, TOTP, adminGrant, authorization tests.
3. **002-C:** org application/review, locations, invites, role/assignment lifecycle, HTTP API; customer read-only ports.
4. **002-D:** full negative/security/concurrency tests and `./gradlew clean test bootJar`.

Это **один PR** с четырьмя проверяемыми коммитами/этапами. После каждого этапа Cursor показывает результаты реальных тестов; не ждать согласования по уже перечисленным решениям, не начинать следующий PR.

## Не меняем утверждённое

- ERD-02 семь таблиц + outbox baseline остается без изменений; v0.3 DDL не запускаем здесь.
- Первое одобрение не создаёт автоматически 30-дневный TRIAL: его будущая **Billing**-транзакция должна потреблять событие одобрения идемпотентно, а до тех пор любые loyalty операции запрещены.
- PLATFORM_ADMIN не получает сквозной доступ к таблице Customer по умолчанию.
- STAFF invitations не требуют email/SMS-провайдера.
