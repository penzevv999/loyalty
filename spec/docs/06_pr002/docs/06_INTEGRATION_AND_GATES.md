# PR-002 integration boundaries / release gates

## PR-001 status and retention

Based on the user's reported final local run: `./gradlew clean test bootJar` — 30/30 PASS, bootJar built; security reviewers confirmed corrections F-01—F-04. PR-002 **must preserve all existing tests, production guard, actuator health, V1 migration and Gradle stack**. Do not reset the project or replace current `src` tree. Github Actions CI not independently verified.

## Migration sequencing

1. Already deployed: `V1__bootstrap.sql` creating `infrastructure` schema.
2. In PR-002: `V2__identity_organizations_customers.sql`: staff/user auth, org/location/staff/invites, Customer/Membership, Audit.
3. Later: `V3__infrastructure_outbox.sql` (name indicative only), infrastructure owns common Outbox; actual migration after concrete event publishers.
4. Later: Loyalty migration from ERD-02 v1.0 based on tested v0.3 DDL and new tenant FKs. **Never renumber or overwrite applied Flyway migrations.**
5. Later: Billing + SMS OTP + Wallet last. Location `ACTIVE` granted only with Billing confirmation, first TRIAL only upon approved org and activated billing logic; 30 days agreed, but none of this implemented in PR-002.

## Ports / cross-module dependencies

- `identity.application.StaffPrincipalResolver` → authenticated staff ID/session ID, checks disabled/revoked/expires every protected request.
- `identity.application.AdminAuthorization` → validate user role via `organizations.application.RoleReader` and scope adminGrant; identity must not read Organizations DB tables with ad hoc SQL.
- `organizations.application.OrganizationAccess` → `requireAdmin(orgId, session, grant)` / `requireBaristaAssignment(orgId,locationId,session)`; tenant context explicit.
- `organizations.application.LocationStatusReader` → NEW/ACTIVE/ARCHIVED; **do not return operational=true based only on APPROVED**.
- `customers.application.MembershipReader` → `findByOrganizationAndId(orgId, membershipId)` with tenant in SQL; returns metadata state (no phone).
- `customers.application.VerifiedPhoneProvisioning` → **interface declaration only for future SMS verified claims**, no production implementation and **no HTTP controller** in PR-002.
- `infrastructure.audit.AuditWriter` → write allowlisted audit_event inside caller transaction.

Forbidden: Customers import Identity implementation, Loyalty DDL placed in Organizations V2, Business modules manually create new DataSource, Wallet/package/provider in PR-002.

## Legal/security gates not silently closed

- Russian legal grounds for personal data processing, storage geography, deletion, subject rights and true roles of data controller/processor require legal counsel before serving real Customers. This design uses encrypted phone and keyed HMAC but cannot replace legal review.
- External SMS provider, actual SMS delivery and OTP limits must be designed and validated before public Customer enrollment. No bypass allowed.
- Platform first-admin onboarding requires controlled offline provisioning (documented operator procedure, no default/shared credentials). Implement operator bootstrap in PR-002 with single-use/manual mechanism or hard fail startup for missing Platform Admin in prod? **No forced bootstrap seed** on app start; if CLI is deferred, public approval remains inaccessible until provisioned securely. For PR-002 acceptance an operator bootstrap via explicit command (not public endpoint) is required.
- Customer exit/rejoin, verified change of number and JIT platform support require identity/legal verification and audit; do not expose endpoints in PR-002.
- RPO/RTO, SLA, Wallet channel regional availability, 54-FZ fiscalization and paid tariffs remain launch gates, not PR-002 development blockers.
- Production DB role separation (DDL vs runtime), TLS ingress, backup/restore and email account recovery are **deployment/security gates**, not assertions of this PR.

## Architecture interface with API-01

API-01 future Bearer is **opaque staff token** issued by PR-002; Admin endpoints additionally require `X-Admin-Grant`. Customer `memberContextToken` is separate future proof issued after Wallet verification; it is **not** staff Bearer or TOTP grant. Neither `customer_id` nor `membership_id` alone proves physical presentation of Wallet credential.

- Future Barista check uses org/location assignment, org APPROVED, and Billing grants location operational ACTIVE (not implemented).
- Future Loyalty requires Membership ACTIVE and composite `(org,membership)` lookup; future Loyalty needs correct FKs once migrated.
- Future admin cancel checks ADMIN + org scope grant + reason, barista cancel checks BARISTA assignment + actor + 5min.
- Cross-org overlap same INN is never a basis for authorizing access.

## Explicit non-promises

PR-002 completion does **not** mean: production customer onboarding, working loyalty cards, Wallet/OTP availability, paid subscription operation, tax compliance, complete PII erasure, JIT support access, or production-ready SLA.
