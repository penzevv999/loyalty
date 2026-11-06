-- Manual purchase limits for one organization.
-- Not a Flyway migration. Do not put this file on the migration classpath.
-- Without this row, manual accrual stays forbidden. Do not insert a fail-open default.
-- Amounts are integer kopeks. Currency is RUB. The day boundary is organization.timezone_id.
-- STAFF_ATTESTED means the barista attests that the receipt is already paid.
-- This script does not verify a POS sale and does not enable POS_VERIFIED.

-- 1. Turn the feature on only for the deployment that should accept manual purchases:
--    loyalty.purchase.manual.enabled=true
--    Restart is required. The synthetic demo subject stays rejected.
--    Customer QR and the staff browser keep their own flags.

-- 2. Replace the organization id, the staff user who records the policy, and the caps.
--    Example caps: 5 000.00 RUB per receipt, 50 000.00 RUB per barista per local day,
--    20 000.00 RUB per membership per local day, at least 2 minutes between manual purchases
--    of the same barista or the same membership.

INSERT INTO loyalty.manual_purchase_policy (
    organization_id,
    currency_code,
    max_check_kopeks,
    max_staff_daily_kopeks,
    max_membership_daily_kopeks,
    min_interval,
    updated_by_user_id
) VALUES (
    '00000000-0000-4000-8000-000000000000',
    'RUB',
    500000,
    5000000,
    2000000,
    interval '2 minutes',
    '00000000-0000-4000-8000-000000000001'
);

-- A later change replaces the same primary key. It does not rewrite loyalty.operation.
-- min_interval of 0 seconds is an explicit "no wait", not an omitted policy.
--
-- Daily and frequency limits count loyalty.operation rows for STAFF_ATTESTED purchases
-- (kind PURCHASE, scope PURCHASE_POINTS or PURCHASE_STAMPS, status COMPLETED or PENDING).
-- The clock is coalesce(committed_at, created_at) in organization.timezone_id.
-- A COMPLETED purchase_authorization is not required. Cancel and expiry do not remove
-- an operation that Core already committed.
--
-- If Core committed and the authorization is still not COMPLETED, restart the application
-- or call the purchase routes again. Recovery links the existing operation. It does not
-- create a second one. Startup recovery runs even when the manual-purchase flag is off
-- and only repairs rows that already exist.
-- A lost browser response is repaired by the same server path. The original POST is not
-- required. The same Idempotency-Key and the same amount return the original operationId.
-- A different amount returns IDEMPOTENCY_CONFLICT.
--
-- A 503 after a committed operation is not a license to enter the purchase again as new.
-- The next quota check includes that operation. A lock timeout must not be retried with
-- a new authorization for the same receipt until the first outcome is known.
--
-- Cancel and confirm share the purchase_authorization row lock. Confirm rechecks
-- ACTIVE, expiry, ownership, location and the stored key, hash and amount after that
-- lock and holds it across the Core commit. A cancel that committed CANCELLED first
-- cannot be followed by a Core accrual. A Core commit that landed first is returned
-- by cancel; cancel does not report a purchase that was cancelled without an accrual.
--
-- An ACTIVE amount with no Core operation is a temporary reservation. It counts toward
-- the daily cap only while expires_at is still in the future. Startup recovery and the
-- quota check expire such a row once Core can no longer commit it. Logout, a revoked
-- StaffSession and a process restart do not keep that reservation. A committed
-- operation is not released and is not moved into a later organization-local day.
-- Cleanup does not write the ledger. Do not hide an abandoned reservation with a
-- quota filter alone while a confirm can still commit it.

-- UPDATE loyalty.manual_purchase_policy
-- SET max_check_kopeks = 500000,
--     max_staff_daily_kopeks = 5000000,
--     max_membership_daily_kopeks = 2000000,
--     min_interval = interval '2 minutes',
--     updated_at = clock_timestamp(),
--     updated_by_user_id = '00000000-0000-4000-8000-000000000001'
-- WHERE organization_id = '00000000-0000-4000-8000-000000000000';
