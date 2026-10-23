# PR-002 — Definition of Done и матрица тестов

Каждый testcase проверяется реальным Java Testcontainers/PostgreSQL 17 либо Spring MVC/Security integration test. Mock DB **недостаточен** для tenant, FK, invite races, TOTP, migration; Mockito допустим только для внешних clock/crypto-provider boundaries, но не для подмены текущих правил авторизации.

## Gate A — Migrations / DB structure

| ID | Обязательный тест |
|---|---|
| DB-01 | На чистой PostgreSQL17 Flyway применяет V1→V2; `flyway_schema_history` success по обеим версиям; повторный `migrate` не меняет число строк |
| DB-02 | V2 создаёт ровно запроектированные 13 таблиц + нужные indexes/FK; не создаёт `loyalty.*`, `billing.*`, `wallet.*`, `infrastructure.outbox_event` |
| DB-03 | Две Organization с одним валидным ИНН разрешены; два org id различны |
| DB-04 | Assignment Org-A user/location не может ссылаться на Location Org-B: DB FK error; никакого partial insert |
| DB-05 | Нельзя создать duplicate membership одной Org+Customer; один Customer в двух org разрешён |
| DB-06 | Две активные Customer с одинаковым HMAC-phone не создаются; anonymized допускает NULL phone hash |
| DB-07 | INSERT audit работает; UPDATE/DELETE audit не работают и не меняют строки |
| DB-08 | Flyway V1 не переписывается, кандидат Loyalty DDL остаётся вне runtime-migration |

## Gate B — Staff identity/security

| ID | Обязательный тест |
|---|---|
| ID-01 | Staff signup without role; password BCrypt, plaintext absent in DB/HTTP-response/log |
| ID-02 | Case-insensitive normalized username collision yields 409 and exactly one user |
| ID-03 | Wrong password generic 401, lock after 5 failures for 15min; no username existence disclosure |
| ID-04 | Login produces 256-bit bearer, DB contains only digest; 8h TTL; expired/disabled/revoked token denied |
| ID-05 | Logout revokes session and all grants, immediate deny of admin and staff operations |
| ID-06 | TOTP wrong/pending/replayed code denied; TOTP ±1 skew and 30s step supported; concurrent same step only one accepted |
| ID-07 | TOTP seed encrypted, no plaintext logs; AES key unset in prod causes safe startup or enrollment failure (no zero key/default) |
| ID-08 | User ADMIN role but no `X-Admin-Grant` forbidden for location/invite/revoke/platform decision |
| ID-09 | Barista + Admin same user: barista session alone not admin; org-scoped 10min grant allows own org only; expired grant denied |
| ID-10 | Platform admin grant has no Customer PII/global-read rights; cannot use org grant on another org |
| ID-11 | Role revoke and staff disable invalidate access immediately without restarting app |
| ID-12 | ProductionProfileGuard F-01—F-04 regression suite PR-001 still green |

## Gate C — Organizations / state / invitations

| ID | Обязательный тест |
|---|---|
| ORG-01 | Apply: status SUBMITTED, applicant becomes org ADMIN, one audit, all same transaction |
| ORG-02 | INN 10/12 checksum, invalid INN returns validation error; ZoneId.of validates timezone |
| ORG-03 | Organization approval requires PLATFORM role + scope grant; org admin cannot approve themselves; approved_at immutable on later state changes |
| ORG-04 | Organization APPROVED alone does not activate any Location, grant trial, or permit Loyalty; created Location always NEW |
| ORG-05 | Wrong-org admin/grant cannot access foreign org/location even with same INN; 403/404 and no rows returned |
| ORG-06 | Invite token random 256bit and DB SHA256 only; expires after 24h, accept expired denied |
| ORG-07 | Any authenticated user accepts pending invite regardless of existing org or username; token itself never logs a user in |
| ORG-08 | Two simultaneous accept same token: only one succeeds, exactly one role/assignment, invite status ACCEPTED once |
| ORG-09 | Revoke invitation vs accept race: never both accepted and revoked |
| ORG-10 | Invite ADMIN role cannot authorize admin actions until MFA stepup; BARISTA invite binds one explicit Location |
| ORG-11 | Cannot revoke **last** active admin; concurrent attempts to revoke two different admins leave ≥1 active |
| ORG-12 | Revoke BARISTA role removes/deactivates assignments transactionally |
| ORG-13 | Archive Location disables ALL assignments atomically and preserves historical metadata; restore returns NEW without reactivation |
| ORG-14 | Assignment requires BARISTA role and org-owned non-archived location; cross-org assignment rejected |
| ORG-15 | Repeated archive, restore, unassign do not double audit/mutate; explicit reassignment after restore is required |
| ORG-16 | Platform Administrator creation possible ONLY through explicit secure operator bootstrap; no default/seed admin password, no public role grant endpoint |

## Gate D — Customers readiness (NO OTP bypass)

| ID | Обязательный тест |
|---|---|
| CUST-01 | `customer` globally unique phone lookup HMAC with encrypted fields, no plaintext phone column |
| CUST-02 | `membership` tenant scope FK; queries never return membership of another org, even if customer ID same |
| CUST-03 | Frozen membership state preserved and exposed read-only via internal port; no ledger deletion |
| CUST-04 | HTTP route scan: NO `/customers/register`, `verify-otp`, `membership-create`, dev seed endpoints accessible in prod |
| CUST-05 | Staff/barista/controller cannot retrieve raw phone/encrypted fields via JSON/DTO |

## Gate E — full regression / execution

- `./gradlew clean test bootJar` **actual execution**, all PR-001 tests (previously 30/30) still run and pass, plus PR-002 tests.
- A real Testcontainers PostgreSQL 17 database applies migrations and handles concurrency. If Docker inaccessible, mark FAIL TO VERIFY, **never** invent pass.
- `./gradlew bootJar` Start-Class must remain `dev.loyalty.platform.LoyaltyPlatformApplication`.
- `GET /actuator/health` / liveness / readiness behavior from PR-001 unmodified.
- Secret scanning for `.env`, raw password, OTP/seed, phone values and audit metadata; no generated test secrets in git.
- Spring Security: no `permitAll /**`, no BasicAuth, no Swagger/Actuator enabling sensitive routes.
- API contract matches `contracts/pr002-openapi.yaml` plus detailed semantic rules `docs/04_API.md`.
- Document real run commands, test numbers, schema migration outcome and changed files. PR-002 can be merged only after Codex review (separate workflow, see CODEX doc).

## Scope acceptance note

V2 can be called **a domain foundation**, not a production-ready Customer system. Customer OTP registration, Wallet, real Billing activation and production legal/privacy assessment remain separate gates. Do not mark CUST-04 absence as a defect; it is an explicit protection requirement.
