# 02 — Immutable history, projected balances and SQL invariants

## DB guards inherited from ERD-02 v1.0

- `trg_program_version_immutable` forbids UPDATE/DELETE of published rule snapshots (all `program_version` rows represent published versions).
- `trg_ledger_immutable` forbids UPDATE/DELETE on `ledger_entry`, even for an otherwise authorized application DB connection.
- `trg_operation_guard` prevents UPDATE/DELETE of completed operations; forbids identity/idempotency mutation of unfinished ones.
- `trg_points_lot_identity`, `trg_stamp_cycle_identity`, `trg_reward_identity` protect immutable identity/snapshot columns but allow permitted projection fields.
- `trg_apply_ledger_entry` is an AFTER INSERT trigger. Ledger insert with `account_sequence=previous account.version+1` updates `account.balance` by `account_delta` and `account.version` to the sequence. If `points_lot_id` is set, it also applies `lot_delta` to `points_lot.remaining_quantity`.
- Signed `account.balance` and negative `stamp_cycle.progress` are **allowed** (debt semantics). Do not add `CHECK(balance>=0)`.

## Required atomic failures

Tests must prove that when trigger fails (wrong sequence, absent reference, invalid/expired lot restoration or negative remaining lot), the **whole enclosing transaction** rolls back including ledger entry and projected updates. Do not merely test an exception without re-reading balances, versions and ledger counts.

Use account lock `SELECT ... FOR UPDATE` as a **future command contract**, not an implemented Loyalty Engine API. SQL fixture tests can exercise lock behavior, but do not implement production purchase/redeem/cancel algorithms in PR-004.

## Projector invariants: exact guarantees and non-guarantees

The trigger enforces local atomic projection changes **when a ledger entry is inserted**. It does not enforce a full journal reconciliation under arbitrary direct UPDATEs or future causal chains. In particular:

1. `account.balance` is a materialized projection; prevent direct writes via future split app/migration DB roles or additional approved safeguards before production money-like use.
2. `points_lot.remaining_quantity` is constrained to `[0,original_quantity]`; restoring into an expired/inactive lot is rejected when `lot_delta>0` (zero/negative deltas follow existing baseline condition and DB CHECKs).
3. Stamp progress, reward status and operation status transitions are **future service responsibilities** in the same transaction. No automatic reward issuance is added by this migration.
4. Uniqueness of a completed cancellation helps, but replay/response consistency and late-cancellation causal debt reduction still require reference reducer and real service tests.
5. Do not add unique "active stamp cycle" index. Reopen behavior not resolved at schema layer.

## Tenant-safety scope

Five new cross-domain FKs ensure that actual V2 relationships exist and cannot be cross-wired by IDs. They do not grant row-level authorization to application users or exclude arbitrary SQL from a highly privileged DB session.
