# 05 — Multi-tenancy, V2 status checks, permissions and release gates

## Concrete V2 facts
- `organizations.organization.approval_status='APPROVED'` required; SUBMITTED/REJECTED/SUSPENDED denied.
- `organizations.location.lifecycle_status='ACTIVE'` and matching `organization_id` required.
- `customers.membership.state='ACTIVE'` and tenant organization required. `customers.customer.status='ACTIVE'` if customer record is read; frozen/anonymized denied.
- `identity.staff_user.status='ACTIVE'` required.
- `organizations.staff_role` must have `(organization_id,staff_user_id,role='BARISTA',status='ACTIVE')` for purchase/redeem; `organizations.location_assignment` must be ACTIVE for location. An admin-only role is **not** a BARISTA assignment by implication.
- For system expiry bundled into an authorized purchase, expiry `operation.actor_user_id=NULL`, `location_id=NULL` and reason is authoritative system maintenance; never allow arbitrary anonymous external expiry.

All checks use UUID tenant scope, never INN, phone, or caller claims. No cross-tenant fallback. Do not log customer PII, bearer, password, OTP, raw event payload, secrets or hash. No direct writes to other domains' tables. The headless service must not rely solely on a trusted DTO claiming permissions.

## Approved read-only eligibility gateway (architecture contract)

Implement an internal `LoyaltyEligibilityReader` **JDBC read-only adapter**, using the **same transaction/connection** as the Loyalty command, and accessing only stable V2 fields. This explicitly authorizes **SELECT/SELECT FOR SHARE only** from owner tables; no foreign table INSERT/UPDATE/DELETE or SQL trigger creation. Prefer reusing an already approved V2 application query interface if it has equivalent lock semantics; never weaken the checks. Queries are parameterized and verify authoritative IDs/statuses:

1. `organizations.organization` row by UUID, `approval_status='APPROVED'` (`FOR SHARE`).
2. `organizations.location` row by organizationId/locationId, `lifecycle_status='ACTIVE'` (`FOR SHARE`).
3. `customers.membership` by organizationId/membershipId, `state='ACTIVE'` (`FOR SHARE`), then `customers.customer.status='ACTIVE'` by referenced customerId (`FOR SHARE`).
4. `identity.staff_user` by staffUserId, `status='ACTIVE'` (`FOR SHARE`).
5. `organizations.staff_role` by organizationId/staffUserId/BARISTA, `status='ACTIVE'` (`FOR SHARE`).
6. `organizations.location_assignment` by organizationId/locationId/staffUserId, `status='ACTIVE'` (`FOR SHARE`).

Use the above row-lock acquisition order consistently inside the business transaction, then lock Loyalty Account. Check owner-module mutation lock order when integrating with existing PR002 code. If it provably creates a deadlock cycle with PR002 mutation paths, stop and submit the concrete lock graph to ChatGPT (do not invent a weaker lock scheme). Gateway is an approved database-level *read contract*, not an endorsement of cross-domain writes or broad access to PII.

### Authorization timing
Validate actor session/role and location assignment in the same transaction as purchase, with consistency protection against concurrent revocation. V2 admin-grant/step-up checks for rule publishing are irrelevant here because PR005 does **not** implement publishing. Future REST adapter must derive staff identity from verified PR002 session; PR005 internal methods never accept an untrusted public caller directly.

## Billing and credential gates not yet built
V2 has no Billing lifecycle, customer QR card credential resolver or SMS OTP workflow. **No production public purchase/redemption route** may be exposed in PR005. Internal PR005 tests call the service with test fixture identities. Before PR007 API release, Billing must gate subscription state (TRIAL/ACTIVE/GRACE, BLOCKED/PAUSED), validated QR context/credential and authorized actor/tenant. Do not implement a production `allowAll` fallback or fake billing adapter and call the result release-ready.

## Fraud / financial boundary
This loyalty command records POS-reported values but does not process actual payments. `grossKopeks` and paidCoffeeUnits are not verifiable against POS here. Financial double-entry reconciliation, cashier POS integration, refunds, rate limiting and monitoring are future release gates. No HTTP 200/201 semantics or endpoint mappings are implemented in this PR.

## Tests
Use two organizations with memberships and locations. Cross-tenant IDs must yield explicit denial, no ledger/lot/reward/operation/outbox mutation. Disabled staff, inactive role, inactive assignment, inactive location, frozen membership, suspended organization: reject with no financial effect. Race between revocation and business command must be handled via consistent row locks or prove equivalent isolation; no stale cached authorization.
