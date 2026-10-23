# 04 — STAMPS purchase, cycles, rewards, redemption

## Stamp purchase
Preconditions: latest program_type STAMPS; at least one paid coffee, grossKopeks >0; paidCoffeeUnits are **only purchased coffees**, excluding reward items. No automatic stamp for other items. No legacy switch or Points redemption in this slice.

Account lock serializes purchases. Require `balance >= 0`; reject `REOPENED` cycle and >1 OPEN/REOPENED cycle. Validate account.balance equals the one OPEN cycle's progress (or zero when no OPEN cycle) in the supported no-debt/no-cancel state.

Insert one PENDING PURCHASE operation with `gross_kopeks=cash_kopeks=grossKopeks`, relevant latest `program_version_id`; zero `requestedPoints` implicit. For `paidCoffeeUnits`, allocate units into cycles in deterministic ordinal order. INSERT **one `STAMP_EARN` Ledger row per nonzero contribution to a specific cycle**, with `account_delta=+contribution`, `nominal_quantity=contribution`, `points_lot_id=NULL`, `lot_delta=NULL`, `stamp_cycle_id` set to that cycle. The sum of `STAMP_EARN.account_delta` equals paidCoffeeUnits. Set each cycle's progress explicitly inside the transaction; account.balance/version change ONLY via the Ledger trigger. **All Ledger entries must correspond to a specific cycle contribution** for audit; choose one `STAMP_EARN` per cycle allocation so `stamp_cycle_id` is never ambiguous. Insert first new cycle with ordinal 1 when absent, threshold/version from latest; otherwise reuse OPEN cycle immutable threshold/version.

Allocate remaining coffees into current cycle up to threshold; after threshold hit:
- mark cycle COMPLETED with `progress=threshold` (never reduce completed historical progress);
- INSERT exactly one AVAILABLE reward for cycle (`UNIQUE(organization_id, stamp_cycle_id)`) **before any Ledger rows referencing `reward_id`**, using `issued_operation_id` of the already-inserted PURCHASE operation;
- append `STAMP_REWARD_CONSUME` Ledger (`account_delta=-threshold`, `stamp_cycle_id=cycleId`, `reward_id=rewardId`, `nominal_quantity=threshold`) and `REWARD_ISSUE` Ledger (`account_delta=0`, `reward_id=rewardId`, `stamp_cycle_id=cycleId`, `nominal_quantity=0`), each with the next account sequence;
- leave issued reward immediately redeemable **in a later separate command**;
- if paid coffees remain, create next OPEN cycle with `ordinal=maxOrdinal+1` and **latest published threshold**, repeat;
- if no paid coffees remain, do not create an empty extra OPEN cycle until next purchase.

When a cycle was started under version N=5 and new same-mode version N=7 is latest, continue old cycle until 5, then next cycle uses 7. Example: progress 4/5, purchase 3 paid coffees → finish old cycle and issue 1 reward; new OPEN cycle 2/7; account.balance=2. Do not duplicate issues on retries.

### Critical accounting caveat
The `STAMP_REWARD_CONSUME` decreases `account.balance`, not the completed cycle's historical progress; completed cycle retains `progress=threshold`. OPEN progress represents unapplied current stamps. A complete cycle with no current OPEN can coexist with balance 0. Every cycle's progress updates inside transaction, independent from ledger Account projection. If `STAMP_EARN` split across cycles, ensure each entry has corresponding allocated stamp_cycle_id and exact delta. Never update `account.balance` directly.

## REWARD_ONLY redemption
One command contains 1..50 distinct UUID rewardIds of one Membership/Organization. Create one PENDING operation kind `REWARD_ONLY`, `gross_kopeks=NULL`, `cash_kopeks=NULL`, `program_version_id=NULL` (historical reward may be redeemed after same-mode version update). Lock STAMPS account, then reward rows ordered UUID, verify tenant+membership+account, status=AVAILABLE and correct cycle/issue operation. Mark `status=REDEEMED`, `redeemed_operation_id=operationId` and insert one `REWARD_REDEEM` Ledger per reward with `account_delta=0`, `reward_id`, `stamp_cycle_id`, seq++. Complete operation and append Outbox.

Two concurrent non-idempotent redemptions of same reward: at most one succeeds. Idempotent replay returns stored result; different request key after already redeemed returns `REWARD_NOT_AVAILABLE` and does not append a second Ledger. No expiration/TTL of AVAILABLE reward. Redemption without paid goods is **not a PURCHASE**, has zero paid coffees, does not issue STAMPS or revenue. Do not re-award a stamp reward during redemption.

**Open product rule deliberately excluded:** redemption restrictions under historical stamp debt. PR005 rejects negative account state; this is not authorization to deploy the restriction as a permanent business rule. Before cancellation/debt release support, this scenario needs user/product decision.

### Dependency-safe cycle and redemption order
The strict order for a completing cycle is: PENDING PURCHASE exists → (cycle exists and is linked to correct account) → STAMP_EARN Ledger for allocated contribution → cycle COMPLETED → reward INSERT → STAMP_REWARD_CONSUME Ledger → REWARD_ISSUE Ledger. An INSERT of a ledger reference to a reward not yet created violates `fk_ledger_reward` in V4; a reward not tied to a valid PURCHASE violates `fk_reward_issued_op`.

For redemption: lock Account then Reward rows in UUID order; check their membership/tenant/state; INSERT PENDING REWARD_ONLY operation first; UPDATE each reward `status=REDEEMED, redeemed_operation_id=operation.id`; insert each `REWARD_REDEEM` Ledger (`account_delta=0`, `nominal_quantity=1`, `reward_id=...`, `stamp_cycle_id=...`, `points_lot_id=NULL`) with contiguous account sequence. The committed purchase/reward operation must have `committed_at` and response snapshot before Outbox append. No reward-only redemption can earn new stamps or modify cycle progress.

**Resource bound:** PR005 accepts 1..100 `paidCoffeeUnits` per purchase; larger counts get a typed validation error *before* any write. This bounds the number of reward/ledger rows produced by a malicious or erroneous caller. The engineering limit is not a statement that lifetime rewards are capped: awards never expire and future purchases may issue unlimited rewards cumulatively. If an approved product constraint contradicts 100 units, stop for architecture clarification rather than silently lifting the bound.
