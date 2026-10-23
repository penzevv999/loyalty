# Codex — independent READ-ONLY PR-004 review

Act as Principal PostgreSQL17 / Java21 / Flyway / Data Integrity reviewer. Review **only** PR-004 integrated Loyalty Engine DDL and tests. Do not change project files, create commits or start PR-005.

1. Read `spec/docs/08_pr004/` including all architectural docs, `04_ACCEPTANCE_MATRIX.md`, candidate V4, current runtime V4 and accepted ERD-02 v1.0 plus V2/V3 DDL.
2. Compare V4 to ERD-02 baseline: exactly seven tables; outbox section removed; exactly 5 V2 integration FK additions; original functions/triggers retained. Identify any other unexplained semantic deltas.
3. Verify Flyway one history V1–V4. No modification to V1–V3 (as far as actual baseline/Git allows). Runtime V4 byte-identical to candidate. Verify catalogs and real PostgreSQL FK enforcement where possible.
4. Trace tenant composite FKs: account→membership; operation→membership/location; program→organization, optional actor existence; indirect closure for lot/cycle/reward/ledger. Use a two-org fixture to rule out false negatives from unrelated CHECKs.
5. Verify immutability triggers and operation guard against UPDATE/DELETE, projection identity guards, ledger insertion trigger, account version/lot delta, rollback for invalid sequence and expired restoration.
6. Verify no erroneous `balance >= 0`, no one-active-cycle unique index, no duplicate infrastructure Outbox, no new Loyalty API/engine.
7. Evaluate all `LDB-01..LDB-44` individually. Show actual test/SQL assertion per ID; explicitly distinguish STATIC VERIFIED, RUNTIME VERIFIED and NOT VERIFIED. Do not accept test names alone.
8. Evaluate possible DB-level flaws (actual structural integrity bugs) with exact source lines, reproducible sequence and minimal fix. Do not request business-level features outside schema PR.
9. If Docker available, run `./gradlew clean test bootJar` with PostgreSQL17 Testcontainers and record migration/test results. If sandbox forbids sockets, report limits; don't confuse platform restrictions with application defects.
10. Verify read-only: report file modification checks and environment limitations.

**Final report in Russian:** verdict `APPROVED / APPROVED WITH COMMENTS / CHANGES REQUIRED / NOT VERIFIED`; table by critical areas; LDB-01..44 matrix; defects with severity/file/line/minimal reproduction; executed test evidence; specific answer whether PR-004 can close. Do not re-audit PR001/002/003 or start another PR.
