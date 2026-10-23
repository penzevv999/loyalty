# 06 — Acceptance matrix LCR-01..LCR-48

Every item requires a meaningful assertion, not only a test name. PostgreSQL 17/Testcontainers mandatory for mutation/concurrency scenarios; unit tests suffice only for deterministic pure functions. Record real method and runtime evidence for each.

| ID | Category | Required scenario and invariant |
|---|---|---|
| LCR-01 | Baseline | V1–V4 unchanged and Flyway linear history public, 7 Loyalty tables and 1 Outbox |
| LCR-02 | Scope | No Loyalty public REST routes or V5/new tables, no Billing/Wallet/SMS implementation |
| LCR-03 | Rules | Valid POINTS v1 JSON parses exact cashback/redemption/lifetime |
| LCR-04 | Rules | Valid STAMPS v1 JSON parses threshold |
| LCR-05 | Rules | Unknown schema/key, malformed stored shapes, fractional/missing values reject, no commit |
| LCR-06 | Rules | Newest same-mode immutable program selected; old Stamp cycle preserves threshold |
| LCR-07 | Rules | Missing program and cross-mode published history reject, no mutations |
| LCR-08 | Ownership | Two org same INN: one cannot use other's Membership/account/location/rules |
| LCR-09 | Ownership | Suspended/unapproved Organization denies mutation, no Outbox |
| LCR-10 | Ownership | Archived Location denies mutation, no Outbox |
| LCR-11 | Ownership | Frozen Membership / anonymized Customer denies mutation |
| LCR-12 | Ownership | Disabled Staff / revoked BARISTA role / inactive assignment denies mutation |
| LCR-13 | Account | Concurrent first-purchase for same membership+asset creates exactly one account |
| LCR-14 | Tx | One command inserts operation, Ledger, Outbox same transaction; rollback removes all |
| LCR-15 | Idempotency | Same key and semantic payload replays the **persisted `jsonb` result** (including original balance/version/IDs after later mutations); count operation/Ledger/Outbox unchanged |
| LCR-16 | Idempotency | Same key with changed amount/member/actor/location/mode rejects without leaking original snapshot |
| LCR-17 | Idempotency | Real DB-barrier parallel same key: one commit, one replay/controlled in-progress, no duplicates |
| LCR-18 | Idempotency | Idempotency scope distinguishes PURCHASE POINTS, PURCHASE STAMPS, REWARD_ONLY |
| LCR-19 | Ledger | Each inserted ledger sequence contiguous and balance/version matches sum of deltas |
| LCR-20 | Ledger | Direct service never manually increments account.balance/version; append-only rows unchanged |
| LCR-21 | Points | 50000 kopeks, spending 100 prior Points, cashback 5% ⇒ cash=40000, earn=20 |
| LCR-22 | Points | Spend uses FEFO `(expires_at,id)`, creates per-lot negative account_delta/lot_delta |
| LCR-23 | Points | New lot initially 0 remaining, Ledger credit creates exact earned remaining; expiry immutable |
| LCR-24 | Points | Same purchase cannot spend freshly earned Points |
| LCR-25 | Points | 100% eligible Points payment allowed, cash=0, cashback=0, purchase kind PURCHASE |
| LCR-26 | Points | Redemption percent 1..100 boundary and integer overflow checked |
| LCR-27 | Points | HALF_UP: fractional cashback 0.49 rounds 0, 0.50 rounds 1; no floating point |
| LCR-28 | Points | Due live lot expired synchronously at post-lock PostgreSQL `clock_timestamp()` cutoff; transaction starting before expiry but acquiring Account lock after deadline CANNOT spend it |
| LCR-29 | Points | Expiry Ledger changes account+lot exactly, terminal EXPIRED, one EXPIRE operation/Outbox per positive due lot |
| LCR-30 | Points | Failed purchase rolls back prior expiry performed inside it; nevertheless cannot spend expired points |
| LCR-31 | Points | Zero earn creates no zero-quantity lot; empty account spend>0 rejected |
| LCR-32 | Points | Negative legacy debt/reconciliation mismatch aborts without mutation, no naive credit |
| LCR-33 | Stamps | paidCoffeeUnits=3 → exactly three stamped units distributed in cycle-specific `STAMP_EARN` Ledger, not inferred from gross; units>100 rejected before write |
| LCR-34 | Stamps | Threshold N reached creates one AVAILABLE Reward, consumes N from account balance |
| LCR-35 | Stamps | More paid coffees than threshold issue multiple rewards; remainder OPEN cycle |
| LCR-36 | Stamps | Existing 4/5, new same-mode N=7, buy 3 ⇒ 1 reward old N5, new progress 2/7 |
| LCR-37 | Stamps | No zero extra cycle; next purchase creates ordinal+1 OPEN with latest rule |
| LCR-38 | Stamps | Retries and concurrent purchases cannot duplicate ordinal/reward or create >1 OPEN |
| LCR-39 | Stamps | Completed historical cycle immutable threshold/progress expected; no arbitrary REOPENED use |
| LCR-40 | Rewards | REWARD_ONLY redeems 1..50 AVAILABLE rewards, records REWARD_REDEEM ledger, balance unchanged |
| LCR-41 | Rewards | Two workers redeem same reward with different keys: one succeeds, other not available |
| LCR-42 | Rewards | Replay same redemption key returns prior result, exactly one REDEEMED effect |
| LCR-43 | Rewards | Free reward-only operation not PURCHASE and awards no new stamps/points |
| LCR-44 | Rewards | Cross-tenant/wrong-account/duplicate reward IDs/ineligible state fail without partial effect |
| LCR-45 | Outbox | Event stable from operationId; `producer=loyalty`, `aggregate_type=loyalty.operation`, `event_type=loyalty.operation.completed` pass real V3 CHECK; privacy-minimized v1 payload; no external deliver in caller TX; PascalCase names rejected |
| LCR-46 | Outbox | Outbox disabled production startup still accumulates un-published events, no fake ACK |
| LCR-47 | Concurrency | Two independent spends on 100 by 80 ⇒ one commits, second fails, balance=20, no double reward |
| LCR-48 | Build | `./gradlew clean test bootJar` green, PostgreSQL17, Flyway V1..V4, regressions, no skipped/errors |

### Mandatory multi-dimensional assertions
Financial tests must assert (a) operation row, (b) account balance and version, (c) lot/cycle/reward projections, (d) ledger entries and causal links where relevant, (e) outbox row, (f) rollback after error. Concurrency tests must prove overlapping SQL transactions via connection/row-lock evidence or deterministic barriers, not only a Java latch.

### Hard stop
Any failure of reconciliation, immutability, idempotency, tenant isolation or bounded lock correctness blocks PR005. Historical debt/reversal scenarios **must** deterministically reject, not be silently processed.

### Additional mandatory assertions (without adding LCR IDs)
- **LCR-14, LCR-23, LCR-34, LCR-40, LCR-45:** verify FK-safe insertion sequence (PENDING operation before Lot/Reward/Ledger; Reward before Ledger referencing reward); no FK violations on valid transaction. Zero-earned POINTS purchase is permitted to have **zero financial Ledger rows** while still committing a PURCHASE operation and Outbox event; do not invent zero-value ledger entries.
- **LCR-15:** after a second command changes the account, replay the first completed key and assert original committed snapshot, not current projections; compare stored `jsonb` structurally.
- **LCR-28/30:** real account row-lock barrier crossing point expiry proves post-lock cutoff; separate failed purchase must roll back any expiry performed within same transaction.
- **LCR-38:** validate `STAMP_EARN` cycle attribution, `STAMP_REWARD_CONSUME` + `REWARD_ISSUE` row sequencing and reward FK existence before ledger references.
- **LCR-45:** real OutboxWriter, real V3 CHECK constraints and transaction rollback on invalid event type. No direct production Outbox insert.
