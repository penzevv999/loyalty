# 07 — Implementation schedule and acceptance gates

## 005-A — Core contracts / safety (no finance yet)
Implement typed rules JSON, status gates, read-only cross-module ports, internal command/result types, strict error classes, current version lookup and well-defined idempotency hash. Unit tests plus V2 integration status tests. Stop if V2 lock-order/owner API mismatch.

## 005-B — Points core
Implement account creation/locking, transactional operation lifecycle, FEFO, synchronous expiry, integer cashback, Ledger sequential inserts, stable Outbox. Unit and PostgreSQL integration tests, especially 2x80 race and expired spent rejection. Verify ledger projections and rollback.

## 005-C — Stamps and Reward redemption
Implement cycles with historical threshold, multiple rewards and independent REWARD_ONLY. Verify previous rule N5 / new N7, reward concurrency, zero effect on balance for REWARD_REDEEM, idempotent response.

## 005-D — Security + regression + independent review
Finish LCR matrix and negative/security/property-based numeric boundary tests; `./gradlew clean test bootJar` PG17/Testcontainers, Flyway V1..V4 immutable, no public routes, no V5. Detailed report and Codex read-only review. Stop before PR006.

## Mandatory quality gates
- No stubbed production eligibility or in-memory ledger.
- No direct updates to account.balance/version in production service; only V4 Ledger projection trigger.
- All money long kopeks; overflow-safe comparisons and integer HALF_UP.
- At most one current OPEN cycle **by service transaction discipline**; DB does not enforce unique partial index, so concurrency tests are essential.
- No making EXPIRE/REWARD_ONLY into valid purchases for analytics.
- No direct writes to other domain tables.
- No partial side effects on negative cases, including duplicate transaction.
- Assert OutboxWriter shares same transaction; no background dispatch assumption.
- No applied Flyway edits, no altered acceptance documents, no new public endpoints.

## Known unresolved product / release gates
- Admin publishing is future, although internal rules reader exists.
- Billing permission to operate is unresolved until Billing module exists.
- SMS/Wallet QR context is not implemented: no public purchase permissions.
- Full causal refunds/debts and switching of mechanisms are deferred to a separately architected PR, not solved in this PR.
- Pre-production DB role and privilege separation remains open from PR004 (direct projection SQL update can bypass service conventions under overprivileged credentials).

## Cursor response template
Summarize steps A-D, list files, mapping LCR-01..48 test methods, actual successful commands, PG version, Flyway checksums, 0 skipped, race evidence, relevant errors, any deviations or open architectural blockers. Review via CODEX_REVIEW_PR005.md. GPT-6 accepts only after independent positive review.

## Preflight blockers that must be checked before coding
- The accepted V3 `aggregate_type`/`event_type` CHECK expressions allow only lowercase `[a-z][a-z0-9_.-]*`. Use `loyalty.operation` and `loyalty.operation.completed`; Java PascalCase class names cannot be stored as event type strings.
- Accepted V4 `fn_apply_ledger_entry` uses `transaction_timestamp()` only for positive Lot mutation guard. Service's FEFO/spend cutoff MUST use fresh DB `clock_timestamp()` after acquiring Account lock; **do not edit V4**.
- Reward/Lot Ledger references are immediate FK checks. Insert PENDING Operation before Lot and Reward, and Reward before Ledger entries with `reward_id`.
- V4 `response_snapshot` is JSONB. Persist/replay its normalized value; do not claim original raw-JSON byte preservation.
- PR005's 1..100 stamp units and 1..50 reward IDs per command prevent unbounded processing; verify no hidden loop over unchecked user input.
- If an accepted V2 authorization mutation lock order conflicts with proposed `FOR SHARE` gateway, stop and show exact lock graph to the architect. Do not substitute stale status checks.
