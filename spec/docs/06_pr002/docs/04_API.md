# PR-002 HTTP API v1 — implementation contract

Canonical machine-readable subset: `contracts/pr002-openapi.yaml`. Все публичные пути `/v1/…` в PR-002; future API-01 Loyalty `/v1/organizations/{organizationId}/…` НЕ реализовывать.

## Auth and grants

| Method | Path | Access | Смысл |
|---|---|---|---|
| POST | `/v1/staff/accounts` | public | staff username/password; 201 без ролей |
| POST | `/v1/staff/sessions` | public | login; вернуть `accessToken`, `expiresAt` один раз |
| DELETE | `/v1/staff/sessions/current` | staff bearer | revoke current session and grants; 204 |
| POST | `/v1/staff/mfa/totp/enroll` | staff bearer | `secret/provisioningUri` один раз, PENDING |
| POST | `/v1/staff/mfa/totp/confirm` | staff bearer | `{code}` → ACTIVE |
| POST | `/v1/staff/mfa/admin-grants` | staff bearer + TOTP code | `{scopeType,organizationId?,code}` → 10min grant |

## Organizations

| Method | Path | Access | Смысл |
|---|---|---|---|
| POST | `/v1/organizations` | staff bearer | заявка SUBMITTED + ADMIN role заявителя |
| GET | `/v1/organizations/{organizationId}` | own active staff role | получить метаданные собственной организации |
| POST | `/v1/platform/organizations/{organizationId}/decisions` | platform grant | `{decision:APPROVE/REJECT,reason}`; only SUBMITTED |
| POST | `/v1/organizations/{organizationId}/locations` | org grant | создать NEW location |
| POST | `/v1/organizations/{organizationId}/locations/{locationId}/archive` | org grant | ARCHIVED + assignments INACTIVE |
| POST | `/v1/organizations/{organizationId}/locations/{locationId}/restore` | org grant | ARCHIVED→NEW; assignments remain INACTIVE |
| POST | `/v1/organizations/{organizationId}/invitations` | org grant | создать 24h secret link for ADMIN/BARISTA |
| POST | `/v1/organizations/{organizationId}/invitations/{invitationId}/revoke` | org grant | revoke pending invite |
| POST | `/v1/invitations/accept` | any staff bearer | token grants role (and initial assignment) once |
| POST | `/v1/organizations/{organizationId}/staff/{staffUserId}/roles/{role}/revoke` | org grant | revoke role, last-admin guard |
| PUT | `/v1/organizations/{organizationId}/staff/{staffUserId}/locations/{locationId}/assignment` | org grant | explicit assign barista |
| DELETE | `/v1/organizations/{organizationId}/staff/{staffUserId}/locations/{locationId}/assignment` | org grant | disable assignment |

**Нет Customer REST endpoints** в PR-002. No raw phone or global search endpoint. Нет `activate-location` или `approve-as-org-admin`; нельзя выдавать `ACTIVE` без Billing.

## Request / response examples

Register staff:
```json
{"username":"barista_02","password":"local-test-example-strong-password"}
```
201: `{"staffUserId":"<uuid>","username":"barista_02","status":"ACTIVE"}`. Password never reflected.

Login:
```json
{"username":"barista_02","password":"local-test-example-strong-password"}
```
200: `{"accessToken":"<opaque-secret>","expiresAt":"<RFC3339>"}`. Session `Authorization: Bearer <opaque-secret>`.

Step-up:
```json
{"scopeType":"ORGANIZATION","organizationId":"<uuid>","code":"012345"}
```
200: `{"adminGrant":"<opaque-secret>","expiresAt":"<RFC3339>"}`; send `X-Admin-Grant: <opaque-secret>` plus bearer token on privileged endpoints. Code string exactly six digits (leading zeros allowed).

Organization application:
```json
{"inn":"7707083893","legalName":"ООО Пример","displayName":"Кофейня Пример","contactName":"Контактное лицо","contactEmail":"contact@example.test","timezoneId":"Europe/Moscow"}
```
201: `{"organizationId":"<uuid>","approvalStatus":"SUBMITTED"}`. Note: test INN should meet checksum validation in fixtures; example here is illustrative, not an assertion of legal entity identity.

Create invitation (only approved org, org grant):
```json
{"role":"BARISTA","locationId":"<uuid>"}
```
201: `{"invitationId":"<uuid>","inviteToken":"<opaque-secret>","expiresAt":"<RFC3339>"}` — last chance to copy token; never GET token from server again. Link construction remains frontend responsibility, no email/SMS send.

Accept invitation (any logged-in staff):
```json
{"inviteToken":"<opaque-secret>"}
```
200: `{"organizationId":"<uuid>","role":"BARISTA","locationId":"<uuid>"}`. A second submit of same token receives `409 INVITATION_ALREADY_USED` (no second grant).

Errors: same as `03_TRANSACTIONS.md`, standard body `{"code":"ACCESS_DENIED","message":"...","traceId":"..."}`. `404` for foreign/unknown IDs to avoid existence leaks; `403 MFA_REQUIRED` when own scoped admin role but no valid grant.

## Rules to prevent Cursor guessing

- `X-Admin-Grant` is required on create location/invite/role edits/approval. Never use role alone or TOTP-active flag as elevated session.
- Public staff registration is staff account **only**, not Customer registration and does not grant any org role automatically.
- Organization applicant auto-granted ADMIN in its new SUBMITTED org; actual admin operations require TOTP grant, and org APPROVED when relevant.
- No need to send phone OTP in staff signup; no email verification provider in MVP staff design. Manual invite is authority to join staff.
- Admin grants never appear in URI/query string; pass only header.
- Use `@Validated` DTOs, no Spring entity serialization, no accidental PII exposure through exception handlers.

## Ответы API: обязательные поля (не выбирать самостоятельно)

| API operationId | HTTP | JSON поля при успехе |
|---|---|---|
| registerStaff | 201 | `staffUserId`, `username`, `status=ACTIVE` |
| loginStaff | 200 | `accessToken`, `expiresAt` (token однократно) |
| logoutStaff | 204 | пустое тело |
| enrollTotp | 200 | `secret`, `provisioningUri` однократно, `Cache-Control:no-store` |
| confirmTotp | 204 | пустое тело |
| issueAdminGrant | 200 | `adminGrant`, `expiresAt` однократно |
| applyForOrganization | 201 | `organizationId`, `approvalStatus=SUBMITTED` |
| getOwnOrganization | 200 | `organizationId`,`displayName`,`approvalStatus`,`timezoneId` — без контактных PII для Barista |
| decideOrganization | 200 | `organizationId`,`approvalStatus`, при APPROVE `approvedAt` |
| createLocation/archiveLocation/restoreLocation | 201/200/200 | `locationId`,`organizationId`,`name`,`addressText`,`lifecycleStatus` |
| createStaffInvitation | 201 | `invitationId`,`inviteToken`,`expiresAt` однократно |
| revokeStaffInvitation | 204 | пустое тело |
| acceptStaffInvitation | 200 | `organizationId`,`role`,`locationId` если BARISTA |
| revokeStaffRole, assignBaristaLocation, unassignBaristaLocation | 204 | пустое тело |

`200`/`201` / `204` должны соответствовать OpenAPI. Для списка Location в будущем потребуется GET endpoint, но **в PR-002 он не добавлен**; не придумывать его без обновления контракта. Поля `secret`, `inviteToken`, `adminGrant`, `accessToken` нигде не появляются в GET, журналах и audit.
