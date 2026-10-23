# 08 — Corrections, compatibility trace and evidence level (v2.0)

The prior PR005 handoff v1 is **superseded**. This is a documentation/specification revision only; no application code or migration has been executed in this workspace. PR001–PR004 remain ACCEPTED, V1–V4 immutable.

| ID | v1 defect / ambiguity | v2 resolution | Source-of-truth compatibility |
|---|---|---|---|
| FIX-01 | `aggregateType=LoyaltyOperation`, `LoyaltyOperationCompleted` use uppercase and violate V3 CHECK regex | Persist `aggregate_type=loyalty.operation`, `event_type=loyalty.operation.completed` | Accepted PR003 V3 `ck_outbox_aggregate_type`, `ck_outbox_event_type`, PR003 01_EVENT_MODEL |
| FIX-02 | `transaction_timestamp()` frozen before Account row-lock wait could authorize already expired lots | Read `clock_timestamp()` **after** Account lock, use the same as-of cutoff for expiry and FEFO. Define time boundary precisely | V4 projector uses `transaction_timestamp()` for positive lot_delta only; existing spending/expiry nonpositive deltas require service guard |
| FIX-03 | Stamps text left ambiguous whether Reward existed before Ledger referenced it | Explicit PENDING Operation → Cycle → Earn Ledger → Reward INSERT → Reward-consume/issue Ledger; FK-safe redemption | V4 `fk_reward_issued_op` and `fk_ledger_reward` immediate FK |
| FIX-04 | Points pseudocode could be followed in non-FK order, expiry Lot references not made explicit | Require PENDING operation before Lot, each EXPIRE operation before its Ledger, earning lot before earning Ledger | V4 `fk_points_lot_operation`, `fk_ledger_operation`, `fk_ledger_lot` |
| FIX-05 | Replay demanded literal byte-for-byte JSON snapshot, impossible to infer from stored JSONB original source | Replay persisted semantic JSONB snapshot, with deterministic serialization if needed | V4 `operation.response_snapshot jsonb` |
| FIX-06 | Unbounded paidCoffeeUnits could create massive numbers of Stamp cycles/rewards in one transaction | Typed range 1..100 per purchase, same protocol provides cumulative unlimited rewards | Service resource/safety bound; no V4 DDL change |
| FIX-07 | Acceptance matrix did not explicitly test failure edges above | Add focused assertions under LCR-14/15/23/28/30/34/38/40/45 | PR005 06_ACCEPTANCE_MATRIX |

## Source cross-check
- `spec/db/migration-candidate/V3__infrastructure_outbox.sql`: lowercase regex, aggregate ID, JSON object and 64KiB writer payload policy.
- `spec/db/migration-candidate/V4__loyalty_engine.sql`: seven tables, `points_lot`/`reward`/`ledger_entry` FK, `operation` response_snapshot jsonb, projector time guard.
- `spec/db/migration-candidate/V2__identity_organizations_customers.sql`: `organizations.organization.approval_status`, `location.lifecycle_status`, `staff_role.status`, `location_assignment.status`, `customers.membership.state`, `customers.customer.status`, `identity.staff_user.status`.

## Known limits, not defects fixed by this package
- Only candidate SQL/architecture ZIPs (not latest PR005 Java implementation) were available for this review. An actual repository check, PostgreSQL17 integration and Gradle `clean test bootJar` are still required by Cursor.
- The V4 projector uses a transaction-start cutoff for positive lot_delta; v2 does not pretend to change this. Post-lock command cutoff is an as-of linearization boundary, not a continuous wall-clock guarantee through COMMIT.
- Long lock waits, READ COMMITTED anomalies against PR002 status mutations and actual package/API names need integration checks in the running repo. Stop for the architect if the approved lock strategy causes a deadlock cycle.
- No late cancellation/debt, mechanic switching, user-facing purchase API, program publication, Billing, SMS or Wallet is authorized by this package.
