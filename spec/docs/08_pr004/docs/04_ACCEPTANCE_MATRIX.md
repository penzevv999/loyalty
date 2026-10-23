# 04 — Acceptance matrix · LDB-01..LDB-44

**All cases must have actual assertions in PostgreSQL17/Testcontainers** unless explicitly static (candidate bytes, routes). A JUnit method may cover multiple LDB IDs. A test name without the assertion does not count. Runtime results are pending Cursor. Test-only fixtures are allowed; no production Loyalty API/service is authorized.

| ID | Focus | Required proof |
|---|---|---|
| LDB-01 | Flyway V1→V4 | Clean PG17: four successful versions 1,2,3,4, V4 single execution; no failed row. |
| LDB-02 | Repeated migration | Second migrate/startup adds no migration history rows. |
| LDB-03 | Object count | Exactly seven physical Loyalty tables, no extra business tables. |
| LDB-04 | SQL candidate | Runtime V4 bytes equal supplied candidate; only one new runtime migration. |
| LDB-05 | Historical migration regression | Recorded V1/V2/V3 hashes unchanged vs known baseline/previous accepted fixture. |
| LDB-06 | Single Outbox | Only V3 outbox_event exists; its columns/indexes/guard are not recreated or altered. |
| LDB-07 | DDL indexes and triggers | Required Loyalty indexes, keys, 5 inter-domain FK constraints and baseline trigger functions exist. |
| LDB-08 | No Loyalty API | No new /loyalty purchase/redeem/cancel REST routes or production business service. |
| LDB-09 | Program→Organization FK | Invalid organization ID in program_version rejects with fk_loyalty_program_organization; valid succeeds. |
| LDB-10 | Account→Membership FK | Valid composite org+membership accepted; unknown membership ID rejected. |
| LDB-11 | Operation→Membership FK | Valid composite accepted; foreign or unknown membership rejected. |
| LDB-12 | Operation→Location FK | Matching non-null location accepted; foreign org location rejected. |
| LDB-13 | Operation→Actor FK | Existing staff actor accepted; unknown staff ID rejected. |
| LDB-14 | Nullable system actor/location | Operation with location_id=NULL and actor_user_id=NULL is accepted for a valid membership. |
| LDB-15 | Cross-tenant Membership | Account using org A with org B membership UUID rejected; no surviving account. |
| LDB-16 | Cross-tenant Location | Operation with org A membership and org B location UUID rejected; no surviving operation. |
| LDB-17 | Duplicate INN tenant isolation | Two orgs with same valid INN remain distinct via UUID; cross references rejected. |
| LDB-18 | Cross-tenant Program Version | Operation or stamp_cycle referencing another org rule ID rejected by baseline composite FK. |
| LDB-19 | Points Lot tenant isolation | Lot referencing foreign org/account/origin operation rejected. |
| LDB-20 | Stamp Cycle tenant isolation | Cycle referencing foreign org/account rejected. |
| LDB-21 | Reward tenant isolation | Reward referencing another membership/account/cycle/operation rejected. |
| LDB-22 | Ledger tenant isolation | Ledger op and account must share org and membership; foreign account/op/lot rejected. |
| LDB-23 | Causal Ledger tenant isolation | Related/reversed entry from another account/org rejected; no journal row left. |
| LDB-24 | Program Version immutable | Any UPDATE/DELETE of rule snapshot rejected by database trigger. |
| LDB-25 | Ledger append-only | UPDATE/DELETE of ledger_entry rejected, old row remains. |
| LDB-26 | Completed Operation immutable | UPDATE/DELETE of completed operation rejected after committed_at set. |
| LDB-27 | Operation command identity | Before completion, idempotency_scope/key/request_hash and original link cannot be changed. |
| LDB-28 | Points Lot immutable identity | Cannot update ID/org/member/account/origin/expiry/original quantity/created_at; projection fields allowed when valid. |
| LDB-29 | Stamp Cycle immutable identity | Cannot update threshold/version/ordinal identity; progress/status projection may change. |
| LDB-30 | Reward immutable identity | Cannot rewrite reward→cycle/issue operation/identity; status progression is projection. |
| LDB-31 | Rule numbering | Version number positive and unique per organization. |
| LDB-32 | One Account per asset | Same org+membership+asset_type rejected; POINTS and STAMPS accounts both permitted. |
| LDB-33 | Operation idempotency index | Same org+scope+key second row rejected; same key across org allowed; pair completeness enforced. |
| LDB-34 | Completed cancellation uniqueness | Only one COMPLETED CANCEL per original operation/org; another completed cancellation rejected. |
| LDB-35 | Stamp ordinals | Same org+account+ordinal rejected; threshold>0 and ordinal>0. |
| LDB-36 | Reward uniqueness | At most one reward for an org+stamp_cycle_id. |
| LDB-37 | Points Lot checks | remaining in [0,original], inactive remaining=0, state enum enforced. |
| LDB-38 | Ledger structural checks | lot_delta and points_lot_id both present or both null; account_sequence>0 and unique per account. |
| LDB-39 | Account/Lot projection success | Insert valid ledger under locked account → account.balance/version and lot.remaining change in one commit. |
| LDB-40 | Invalid sequence rollback | Wrong account_sequence raises SQL error; ledger/account/lot values remain unchanged. |
| LDB-41 | Expired/inactive lot restoration | Positive lot_delta into expired/inactive lot raises error; all transaction writes roll back. |
| LDB-42 | Signed debt and causal ordering | Negative account.balance allowed; related/reverses entries must precede current account_sequence. |
| LDB-43 | Atomic write alongside existing Outbox | In test-only caller transaction, new domain row + accepted PR-003 OutboxWriter commit/rollback together. No production publisher added. |
| LDB-44 | Overall regression and artefact | Existing PR001-003 tests + new tests pass on PG17; clean test bootJar; Start-Class correct; prod dispatch default disabled. |

## Required negative-test pattern

1. Create two fully valid, distinct organizations with V2 staff applicant; valid V2 customers need conforming encrypted-phone bytes, HMAC, key_version and verified_at; then memberships and locations. Avoid an unrelated FK or CHECK failure masking intended test.
2. Capture SQLSTATE and constraint name on expected invalid write. For trigger checks capture specific error message/SQLSTATE. Assert no unwanted rows or projection changes survived, not merely exception.
3. Restore/ROLLBACK fixture data without breaking the shared Testcontainers database. Ensure tests do not depend on test order or global IDs.
4. For `LDB-39..41`, do not bypass the baseline ledger trigger; assert exact account.version, balance, lot remaining and ledger count after commit and after rejected tx.
5. For `LDB-43`, use V3 `OutboxWriter.append()` inside the SAME Spring/JDBC write transaction. Assert event present after commit and absent after rollback. Do not inject a fake production transport.
6. When batch/parallel tests are added, prove transaction overlap at PostgreSQL level when claiming concurrency, or label only schema-level enforcement.

## Acceptance output format

Every LDB ID → test method → assertions/SQL object → PASS/FAIL/NOT VERIFIED → test environment. Record Flyway V1–V4, build results and exact test counts. A failed/untested required case blocks PR acceptance.
