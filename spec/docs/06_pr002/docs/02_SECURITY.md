# Security PR-002 — обязательная реализация

## Staff login, не Customer login

`POST /v1/staff/accounts` регистрирует **staff_user без ролей** с нормализованным lowercase username `[a-z0-9._-]{3,64}` (начало alnum). Пароль 12–128 символов, BCrypt strength **12**. Успешная самостоятельная регистрация **не даёт Platform/Admin/Barista полномочий**. Роль Platform Admin назначает только operator-bootstrap вне публичного API.

`POST /v1/staff/sessions`: проверка password, ответ один раз возвращает 256-bit opaque access token (Base64URL, без padding). В DB только SHA-256 токена; TTL **8 часов**. Ошибка логина единая `INVALID_CREDENTIALS`, не выдавать существование username. После 5 неуспешных попыток блокировать аккаунт на 15 минут атомарным обновлением по row lock; throttle по IP/username на уровне gateway обязателен до public launch, но PR-002 обязан оставить audit отказов с запретом PII/паролей в metadata.

На **каждом** защищённом HTTP request: `Authorization: Bearer <token>`, hash, DB lookup по токену, срок, revoked_at, staff.status; никакого JWT self-contained stale claims; no elevated permissions by cookie state. `DELETE /v1/staff/sessions/current` отзывает session и все grants этой session атомарно. Токены не логировать и не возвращать в списках/diagnostics. CORS deny by default, CSRF неприменим к Authorization header при отсутствии cookie-auth; не включать Basic/FormLogin/default generated users. `Cache-Control: no-store` на auth responses.

Production API обязателен HTTPS через reverse proxy/ingress (определение TLS и forwarded headers на deployment), локальный HTTP только local/test. Не хранить bearer token в server logs/URLs.

## TOTP enrollment и admin grant

- Стандарт RFC6238: HMAC-SHA1, 6 цифр, 30-секундный шаг, clock skew ±1 шаг; server clock по UTC. Секрет 160+ random bits, зашифрован AES-256-GCM (key version хранить), master key из секретов окружения, не source code.
- `POST /v1/staff/mfa/totp/enroll` — login нужен; возвращает одноразовый secret/provisioning URI только в ответе, never log/persist plaintext. **MFA enrollment заменяет PENDING**, но запретить пере-enroll действующего MFA без контролируемого recovery процесса (не в PR-002).
- `POST /v1/staff/mfa/totp/confirm` — TOTP code подтверждает и переводит factor в ACTIVE; accepted time-step сохраняется монотонно, повтор того же step (в том числе конкурентный) не проходит.
- `POST /v1/staff/mfa/admin-grants` — активная session + ACTIVE TOTP + подтверждение кода, Scope PLATFORM или конкретный ORGANIZATION. Проверить соответствующую **текущую** роль и статусы. Выдать отдельный криптослучайный adminGrant token на **10 минут**; сохранить SHA-256 в `identity.admin_grant`, привязать к `staff_session_id`, scope и optional org ID.
- **Каждый** привилегированный HTTP запрос требует и staff Bearer, и `X-Admin-Grant`, действующий 10 минут, точное соответствие сессии, роли, org scope и неприостановленному состоянию нужного scope. Доступ не становится admin от единственного role claim / наличия TOTP записи / успешного user login.
- Изменение/отзыв роли или staff DISABLED отзывает grants соответствующего scope и/или все user sessions в **той же транзакции**. Проверять роль заново при каждом запросе; отсутствие immediate revoke недопустимо.
- Отдельный grant PLATFORM не даёт Customer PII access; поддержка JIT из SEC-03 появится позже и не реализуется общим admin bypass.

## RBAC матрица

| Действие | Auth | Дополнительно |
|---|---|---|
| Staff signup/login/TOTP enroll/confirm | Без login для signup/login, session для MFA | No admin role required to enroll |
| Заявка Organization | staff session | Заявитель получает ADMIN в этой org; org SUBMITTED, операции заблокированы |
| Просмотр собственной Organization | staff session + active org role | Нет доступа к чужой org, не раскрывать наличие через 404 |
| Изменение Organization/Locations/roles/invites | active ADMIN role + matching organization adminGrant | MFA обязательно даже если Barista role в этой org |
| Подтверждение/отклонение Organization | active PLATFORM_ADMIN + platform adminGrant | Не даёт по умолчанию персональных данных клиентов |
| Принятие invite | authenticated staff session + valid token | Любой user, даже не связанный заранее с org; token сам по себе не дает login |
| Loyalty по Location в будущем | active BARISTA + active location assignment + org approved + location billing operational | PR-002 только exposes authorization policy; не проводит операции |
| Customer/Membership lookups | только internal Customer port с tenant context | Ни бариста, ни Platform Admin не получают глобальный список клиентов |

Запретить последовательность «залогинен как Barista → вызвал Admin API потому, что у того же пользователя есть роль ADMIN, без TOTP step-up».

## Tenant isolation

- Tenant-scoped запросы выполняются **только** с TrustedOrganizationContext, построенным внутри service после проверки session + role/grant. HTTP org ID не считается trusted.
- **Никогда** не возвращать `customer.phone_ciphertext`, `customer.phone_lookup_hmac`, сырой телефон staff/barista. SEC-01: будущий DTO с маской, отображаемым именем и membership ID только.
- Список организаций/точек доступен лишь своим пользователям, за исключением approval queue для Platform Admin без PII клиента.
- FK `(organization_id, location_id)` во всех назначениях. Принимать user IDs из path допустимо, но организация и роль проверяются под блокировкой.

## Invite security

- 256-bit random secret, SHA-256 только в БД. Клиент получает ссылку с токеном **один раз**. TTL 24 часа. `Cache-Control: no-store`. Не писать ссылку/токен в audit/log/metrics.
- ADMIN invites require org adminGrant; BARISTA тоже require org adminGrant как админская операция.
- Принимается любым аутентифицированным staff user: НЕ проверять предварительно email или username против инвайта.
- `SELECT ... FOR UPDATE` на invitation; проверить status=PENDING AND expires_at>clock_timestamp(); после accept атомарно поставить ACCEPTED, добавить/реактивировать role и опционально assignment, аудит. Второй accept проигрывает, даже по другой сессии.
- Принятие ADMIN приглашения даёт роль, но не создаёт adminGrant: пользователь обязан настроить MFA и повысить уровень для admin функций.

## Защита PII Customer

- E.164 normalize строго до HMAC, plaintext phone не записывать в PostgreSQL, логах, audit/Outbox.
- AES-GCM envelope + 32-byte HMAC secret **раздельные ключи**; периодическая ротация и legal data residency — внешние gates. Использовать versioned crypto key.
- Phone uniqueness enforced PostgreSQL unique partial index. Конкурентный SMS-confirm ведёт к одному глобальному Customer, затем per-org UNIQUE membership.
- **PR-002 не содержит OTP verification или публичного Customer create.** Нельзя добавлять test-only API в prod и нельзя seed verified Customer в production с известным тестовым OTP.
- Не придумывать законные сроки хранения, согласия и правила анонимизации без внешней правовой оценки. Membership freeze и данные схематизированы, но endpoint для них заблокирован legal/identity verification gate.

## Audit и безопасность ошибок

- Аудит: `STAFF_REGISTERED`, `SESSION_LOGIN_SUCCESS/FAIL`, `SESSION_REVOKED`, `TOTP_ENROLLED/CONFIRMED`, `ADMIN_GRANT_ISSUED`, `ORGANIZATION_APPLIED/APPROVED/REJECTED/SUSPENDED`, `LOCATION_CREATED/ARCHIVED/RESTORED`, `INVITE_CREATED/REVOKED/ACCEPTED`, `ROLE_GRANTED/REVOKED`, `ASSIGNMENT_ADDED/DEACTIVATED`.
- `actor_user_id`, org ID, correlation UUID, target ID, action, occurredAt — только allowlisted metadata, **не** login/password/token/phone/email/INN/contact-name/full request body.
- Изолировать auditor API; никто не может UPDATE/DELETE события. DB trigger + на staging runtime grants INSERT/SELECT limited.
- Client errors `{code,message,traceId}`, одинаковый ответ на несогласованные/чужие IDs при 404/403 и без PII. Limit sizes/JSON body, validate enums and fields. Не включать stack traces в HTTP.

## Процедура bootstrap первого Platform Administrator (явное техническое решение)

В PR-002 реализовать **одноразовый operator-only CLI**, а не HTTP endpoint, миграционный seed или hardcoded account. Конкретный контракт:

1. Отдельный `OperatorBootstrapMain`, выполняющий CLI с активным `prod`-профилем в non-web режиме, обычным production datasource и Flyway. Запуск должен требовать явного флага `--app.operator.bootstrap-platform-admin=true`; обычный старт приложения никогда не создает Platform Admin.
2. Username и initial password передаются **через одноразовые секреты окружения**, а не командную строку, source code, логи или `.env.example`. Секреты удаляются оператором из окружения по завершении.
3. В транзакции взять PostgreSQL advisory transaction lock с фиксированным namespace для bootstrap; удостовериться в **отсутствии любых ACTIVE Platform Admin**; создать staff user с BCrypt hash и `identity.platform_role` ACTIVE и audit. Если Platform Admin уже есть — отказ без мутаций.
4. Platform Admin после первого входа обязан зарегистрировать ACTIVE TOTP и получить PLATFORM adminGrant. Никакого пропуска MFA даже при bootstrap.
5. Запрещено активировать этот путь через обычный REST-запрос, startup property в long-running production service или user-controlled config. Документировать отдельный безопасный операторский сценарий и тест double-bootstrap.

Наличие этого CLI — критерий DoD ORG-16; операторская процедура не тождественна юридическому полномочию по утверждению организации.
