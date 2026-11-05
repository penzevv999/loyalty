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

-- UPDATE loyalty.manual_purchase_policy
-- SET max_check_kopeks = 500000,
--     max_staff_daily_kopeks = 5000000,
--     max_membership_daily_kopeks = 2000000,
--     min_interval = interval '2 minutes',
--     updated_at = clock_timestamp(),
--     updated_by_user_id = '00000000-0000-4000-8000-000000000001'
-- WHERE organization_id = '00000000-0000-4000-8000-000000000000';
