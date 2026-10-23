# Codex — Independent READ-ONLY PR-005 review

Role: Principal Java Engineer / PostgreSQL finance+concurrency reviewer. Do not edit code/migrations/tests or begin PR006. Inspect accepted V2/V3/V4 contracts and all PR005 implementation + assertions. Evaluate actual execution where environment allows; no false defect from blocked Docker sandbox.

## Highest priorities
1. **Financial invariants:** BigInteger HALF_UP, FEFO ordering, synchronous expiry, no double-spend, no lost Ledger version; actual stored states vs mathematical reference.
2. **Atomicity:** PENDING→COMPLETED operation, Ledger, lot/cycle/reward, OutboxWriter in one write TX; no partial commit on business denial or provider error.
3. **Idempotency:** canonical input hash; stable operation/event IDs; parallel same key; same key different body cannot leak snapshot; no permanent PENDING on accepted commit.
4. **Stamp correctness:** cycle historical threshold, multi-cycle purchase, reward issuance exactly once, no second claim of reward, reward-only effect 0 account_delta.
5. **Security:** V2 tenant/membership/role/location checks, no untrusted context shortcut, no public endpoints, no Billing/QR bypass exposed.
6. **Fail-closed exclusions:** switching, cancellations, negative debt, multi-open/reopened cycles, mixed purchases do not silently execute.
7. **Test quality:** LCR-01..48 coverage based on assertions, not method names; independent concurrency with row lock; all baseline tests maintained.
8. **Migration integrity:** exactly accepted V1-V4, no V5, one shared Outbox, same Flyway history public.

## Expected output
A. APPROVED / APPROVED WITH COMMENTS / CHANGES REQUIRED / NOT VERIFIED.
B. Block status matrix: Money; Points FEFO/expiry; Stamps; Rewards; Idempotency; Atomicity/Outbox; Tenancy/Authorization; Migration/scope; Test evidence.
C. LCR-01..48 detailed mapping actual tests/assertions, STATIC vs RUNTIME vs Cursor reported.
D. Findings severity P0..P3, exact file/line, violation, minimal reproduction, minimal correction. Distinguish production vs test coverage.
E. Commands actually executed, logs, blockers (Docker/Gradle sandbox treated separately).
F. Can PR005 be technically accepted **within its explicitly bounded scope**? Clearly state that a positive verdict does not imply Loyalty Engine MVP completion.

Do not re-open approved PR001–PR004 absent directly related regression. Stop after reporting.

## Additional mandatory PR005 checks in this v2 handoff
- Inspect Outbox event name strings against actual V3 regex CHECK constraints; replay stable eventId, no domain commit on writer failure.
- Inspect PostgreSQL cutoff under real account-lock wait spanning expiry (transaction_timestamp trap); prove row lock evidence.
- Validate V4 reward/lot FK-safe ordering in stamps/points and absence of premature ledger references.
- Verify JSONB replay returns committed operation snapshot after later account mutation, not a regenerated current-state DTO.
- Verify batch bounds, cross-tenant grants and actor revocation races.
