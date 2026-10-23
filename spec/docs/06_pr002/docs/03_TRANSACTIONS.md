# PR-002: транзакции, гонки, инварианты

Все изменяющие команды выполняются на backend в Spring `@Transactional` с PostgreSQL. Никаких SMS/Wallet/HTTP/сетевых вызовов из транзакций. Audit INSERT в той же транзакции, что и изменение роли/точки/организации. При конфликте переводить уникальные constraint violations в детерминированные domain errors, не делать GET-before-INSERT без ограничения.

## T01 — staff account / session

1. normalize username через Locale.ROOT, reject invalid; BCrypt(12) пароль.
2. INSERT identity.staff_user with no roles and audit. Concurrent same username → единственный INSERT, `409 USERNAME_TAKEN` (не для login).
3. Login: после поиска username поставить lock на staff_user для counter/locked_until, BCrypt verify без логирования, generic `401 INVALID_CREDENTIALS` при любых ошибках, создать session token hash и INSERT + audit. Ограничить 5 неудач/15 минут.
4. Logout: lock/update session.revoked_at, revoke attached grants; idempotent logout по собственному токену.
5. Каждая авторизация сначала проверяет hashed session в БД + пользователя ACTIVE; никакой кэш ролей/токенов, дающий stale access после revoke.

## T02 — TOTP + step-up

- Enrollment создает PENDING encrypted secret, подтверждение ACTIVE возможно только правильным кодом.
- Успешный TOTP через условное `UPDATE identity.mfa_totp SET last_accepted_step=:s WHERE staff_user_id=:id AND (last_accepted_step IS NULL OR last_accepted_step < :s)` в транзакции. Параллельный replay и один и тот же 30s-step → только один success.
- Grant создаётся только после проверки ролей/статусов и контура, TTL 10 минут, scope org или platform. **Любая роль и grant проверяются заново в каждом privileged command**, включая org status.
- При отзыве сессии/роли соответствующие grants revoke; при role change также соответствующий audit и invalidation.

## T03 — регистрация Organization

- Только staff user с session; normalize `inn`, validate Russian INN checksum (10/12), `ZoneId.of(timezone_id)`.
- INSERT organization статус SUBMITTED, INSERT staff_role(organization, applicant_user, ADMIN, ACTIVE), INSERT audit. **Одна транзакция**.
- Наличие ADMIN не означает MFA verification и не значит что org APPROVED. Любые реальные Loyalty операции невозможны независимо от этого результата.
- Совпадающий ИНН с другой org допустим. Никакого `findByINN` при Tenant routing.
- Applicant получает ADMIN роль заявки, но сам approve организацию не может.

## T04 — одобрение Platform Admin

- Staff session + active platform role + matching PLATFORM grant.
- `SELECT organization FOR UPDATE`; строго `SUBMITTED -> APPROVED | REJECTED`, заполнить `approved_by`, `approved_at=clock_timestamp()` при первом APPROVE, `approval_reason` при REJECT. Соответствующий audit в той же transaction.
- `SUSPENDED -> APPROVED` допускается отдельной платформенной командой restore в будущем, но **не переназначает `approved_at` и не запускает TRIAL повторно**.
- После commit организация только approved; **Billing TRIAL ещё не создан**. Не создавать фейковую подписку/бесплатный operational bypass. Outbox event будет внедрен при развитии инфраструктуры; на текущем этапе факт `approved_at` — источник будущей идемпотентной инициализации Billing. Нет распределенного exactly once в PR-002.

## T05 — создание/архивация/восстановление Location

- Только ADMIN + org grant, org APPROVED для создания Locations (драфт-организацию можно оставить без точек до одобрения).
- Create: `NEW`, не `ACTIVE`, audit.
- Archive: `SELECT organization FOR UPDATE`, `SELECT location FOR UPDATE`; `NEW/ACTIVE→ARCHIVED`, `archived_at=clock_timestamp()`. В той же транзакции `UPDATE location_assignment SET status='INACTIVE',deactivated_at=... WHERE org=? AND location=? AND status='ACTIVE'`; audit location and assignments.
- Restore: `ARCHIVED→NEW`, `archived_at=NULL`; **никаких UPDATE assignments в ACTIVE**, новая активация/оплата в Billing позже, явные новые назначения админом.
- Idempotency archive/restore: повтор того же запроса возвращает текущее состояние без повторного аудита, если исходный desired state уже достигнут. Изменения состояния версионируются (`version++`).

## T06 — invitation / accept

- Create: ADMIN + org grant; allowed APPROVED org; Barista invite location must belong to org and not ARCHIVED; role ADMIN => location=NULL. Generate random 256-bit secret; store SHA-256, set expires_at exactly created_at+24h; include link only once in response. Audit only invitation ID.
- Revoke: `SELECT invitation FOR UPDATE`, status PENDING; set REVOKED + timestamp. Accepted/expired invite cannot be revoked as active invitation, return deterministic conflict.
- Accept: any authenticated staff account (incl user of another org), token itself is not user authentication. Lock invitation `FOR UPDATE`, check not expired/current PENDING, org still APPROVED, location status != ARCHIVED, actor ACTIVE. Upsert staff_role ACTIVE and optional location_assignment ACTIVE **only via explicit invite**, mark ACCEPTED, audit. Entire block atomic.
- Concurrent same token: only first wins. Expired token remains status PENDING in DB but never accepted after `expires_at`.
- ADMIN invitation does not confer admin grant; MFA required separately.

## T07 — revoke role / last-admin rule

- ADMIN + organization grant required, cannot revoke own last ADMIN role without replacement.
- **Lock org row first** to serialize all mutations of staff roles in that org, then target role row(s). Count ACTIVE ADMIN with an ACTIVE staff_user under that lock; if revoke would leave zero → `409 LAST_ADMIN_REQUIRED`.
- Revoke BARISTA: in same transaction, mark all their ACTIVE location assignments INACTIVE.
- Revoke ADMIN or BARISTA: audit and invalidate relevant active admin grants; on all org operations role must be checked against DB (no role cache), so revoke effective immediately.
- Reactivation of previously REVOKED roles only through new accepted invitation (or explicit admin grant command planned separately); no unauthorized direct role mutation.

## T08 — location assignment

- ADMIN + org grant, org APPROVED, location belongs to org and status NEW/ACTIVE (not ARCHIVED), target staff has ACTIVE BARISTA role.
- Repeated assign same active = idempotent, no duplicate; assigning previously INACTIVE explicitly reactivates and audits.
- Deactivate assignment idempotent, does not revoke BARISTA role. Restore location never auto-restores assignment.

## T09 — Customer and Membership (schema only in PR-002)

- Database prepared for globally unique phone lookup and per-org membership. **No public mutation command** for Customer/Membership in PR-002; no development-only registration endpoint in prod.
- Future flow (outside PR-002): SMS challenge verified → `VerifiedPhoneProof` bound to number/session/intended org → transaction find-or-create global Customer by HMAC → membership UPSERT by (org,customer) → audit. OTP failure/provider outage must never reach DB mutation.
- Membership FROZEN preserves Loyalty balances (legacy ledger). No public freeze/rejoin route in PR-002 until verification and lawful retention strategy.

## Явные риски гонок и SQL блокировки

| Race | Required winner / outcome |
|---|---|
| 2 заявки с одинаковым ИНН | Обе законные, 2 UUID; никакой merge |
| 2 registration same staff username | 1 account, second 409, no duplicate |
| 2 accepts same invite | 1 accepted, второй 409/410, ровно одна grant/assignment |
| revoke invite vs accept | По invitation row lock только одна операция меняет статус |
| revoke 2 разных последних Admin одновременно | org row lock prevents zero admins |
| archive location vs assign | org/location lock order, после archive нет ACTIVE assignment |
| TOTP replay from 2 threads | exactly one accepted time step |
| token revoke vs admin request | re-check session/role in transaction; no stale adminGrant privilege |
| Membership same Customer in 2 org | два membership независимы, same global customer allowed |
| location restore | NEVER auto ACTIVE or auto-enable old barista assignments |

Lock acquisition canonical order: organization → location → staff_role → invitation/assignment for org ops; invitation lock after organization lock for accept. Rejected commands do not modify audit or partial state. Login/TOTP use staff/session-specific locks only.

## Error semantics

- `401 UNAUTHENTICATED` or `INVALID_CREDENTIALS` for login failures.
- `403 ACCESS_DENIED`, `MFA_REQUIRED`, `ORGANIZATION_NOT_APPROVED` for an authenticated but unauthorized user (do not reveal foreign IDs).
- `404 NOT_FOUND` for foreign/unknown org/location/invite by UUID.
- `409 USERNAME_TAKEN`, `INVITATION_ALREADY_USED`, `INVITATION_EXPIRED`, `LAST_ADMIN_REQUIRED`, `STATE_CONFLICT`, `TOTP_REPLAY`.
- `422 VALIDATION_ERROR`, `INVALID_INN`, `INVALID_TIMEZONE`.
- `429 RATE_LIMITED` for login attempts.
- `503` for DB dependency unavailable, no fail-open authorization or OTP.

All errors: `{ "code": "...", "message": "...", "traceId": "..." }`; no credential, phone, contact details or SQL text.

**Особый случай staff DISABLED:** будущий operator-disable должен гарантировать, что пользователь не является последним доступным admin ни в одной организации; публичного disable route в PR-002 нет. Его нельзя делать обходным SQL без ограничения, иначе ADM-11 нарушается.
