# 00 — Architecture decisions and scope

## Baseline
PR001–PR004 ACCEPTED. Spring Boot 4.1.1, Java 21, PostgreSQL 17, Spring JDBC, Testcontainers. Flyway **V1..V4 immutable**; Flyway history remains in `public`. V4 owns exactly seven Loyalty tables; V3 owns Infrastructure Outbox.

## In scope (LCR)
- Internal application commands only: `recordPointsPurchase`, `recordStampPurchase`, `redeemRewards`, `getAccountState`. No client-visible endpoint.
- Latest **same-mode** published `loyalty.program_version` lookup and strict typed validation of its immutable `rules` JSON. Program versions seeded only via trusted integration fixtures during this PR. The administrative publishing command belongs to a later PR.
- Idempotency by `(organization_id, idempotency_scope, idempotency_key)` plus canonical SHA-256 of full semantic command; exactly the committed response snapshot on replay.
- Account creation, deterministic locks, bounded retry of transient PostgreSQL conflicts, same-transaction Ledger/Outbox.
- POINTS: 1 point = 100 kopeks, cash-backed HALF_UP cashback, max redemption percent, FEFO, synchronous expiry before spend, earning as a fresh lot.
- STAMPS: paidCoffeeUnits only, historical threshold of open cycle, multiple cycles/rewards per purchase, reward-only redemption.
- Runtime V2 tenant, membership, location, staff role and assignment validation; no public path to bypass Billing/Wallet/SMS gates.
- Internal typed failure codes, narrow internal read views, audit-safe event payloads.

## Explicitly NOT in scope
- `CANCEL`/refund/rollback of past business operations, compensating debt/causal reducer, negative-balance resolution, STAMP debt, cancellation of redeemed rewards. **No partial implementations or hidden automatic credits.**
- Program type switching (STAMPS↔POINTS), mixed mode/order (POINTS+STAMPS, points + stamp rewards in same purchase), legacy outstanding obligations across mode switch.
- Published program administration / `program_version` writer; account correction (`ADJUST`), batch expiry scheduler, public REST endpoints, QR context resolver, billing checks, Wallet, SMS, analytics and any UI.
- New Flyway migration or schema/trigger changes; new tables; changed API-01 OpenAPI.

## Fail-closed rules
- If ANY existing program_version in a tenant has `program_type` different from latest, abort PR005 commands with `PROGRAM_SWITCH_UNSUPPORTED` (this slice does not support transitions). Same-mechanic version revisions allowed.
- If relevant account balance is negative or stored lot sum is inconsistent after expiry, do **not** silently repair. Abort `ACCOUNT_RECONCILIATION_REQUIRED` / `ACCOUNT_DEBT_NOT_SUPPORTED` and rollback.
- If multiple OPEN/REOPENED stamp cycles are found for one account, abort `MULTIPLE_ACTIVE_STAMP_CYCLES`; no arbitrary picking. If REOPENED exists, abort `HISTORICAL_CYCLE_REOPEN_UNSUPPORTED` (late cancellations absent).
- Invalid or absent typed rules, overflow, unsupported command mode, unknown status/tenant -> reject before creating a committed financial effect.
- Production dispatch remains disabled until a real adapter is deployed. Appending to Outbox does not imply delivery.

## Next planned sequencing (provisional)
PR006: **advanced accounting** — cancellation, debt/reducer, late expiry reversal, controlled reward reissue and mode-switch transitions, independently designed and validated. PR007: public Loyalty API/admin publishing with Billing/OTP/Wallet credential integration gates as needed. Subsequent Billing/Analytics/Wallet/SMS/release work remains. Changes in sequence require explicit architecture decision.

## Why we split
Accepted V4 projections use `account_delta` + `lot_delta`, but no verified complete causal reversal algorithm currently exists. The ARCH-03 expired-debt counterexample forbids naive restore. Implementing cancellation in PR005 would create financial correctness risk. This separation is deliberate, not a claim of MVP completion.
