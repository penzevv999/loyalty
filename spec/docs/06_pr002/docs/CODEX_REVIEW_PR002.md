# Codex independent review brief — PR-002 (separate from Cursor implementation)

**Role:** independent Principal Java/Spring Security Architect / PostgreSQL Reviewer. **READ-ONLY** repository, only temporary diagnostics outside repo; don't implement fixes.

Read `spec/docs/06_pr002/docs/00_SCOPE_AND_DECISIONS.md` through `05_ACCEPTANCE_TESTS.md` and `spec/db/migration-candidate/V2__identity_organizations_customers.sql`; read actual newly applied Flyway V2. Compare code with acceptance matrix, not with Cursor self-assessment.

Priority checks:

1. Tenant escape via UUID from URL, SQL without org filter and same-INN orgs.
2. MFA step-up bypass through role claims, grant from another session/org or expired grant.
3. Authentication bypass by wrong username, locked account, expired/revoked tokens, TOTP replay under concurrency, misconfigured app secrets.
4. Invite single-use + 24h TTL races, token hashes, arbitrary authenticated recipient requirement, last-admin race.
5. Location ARCHIVED → NEW, no hidden activation, no restoration of assignments.
6. Data privacy: no raw customer phone via staff APIs, customer registration without SMS OTP impossible, no public unsafe test seed.
7. SQL schema constraints and FK isolation, Flyway V1→V2, audit append-only and no secret metadata.
8. No Loyalty/Wallet/Billing features accidentally added; still 7-table Loyalty baseline untouched; no outbox table in V2.
9. Preservation of 30 PR-001 tests plus new tests, full clean test bootJar, Docker/Testcontainers evidence. Distinguish unavailable tests from failures.

Do not require SMS provider/Walet/Billing functionality that explicitly does NOT belong to PR-002. Do not modify files. Provide Russian report: APPROVED / APPROVED WITH COMMENTS / CHANGES REQUIRED / NOT VERIFIED; matrix by testcase; evidence and file lines; P0/P1/P2/P3 findings; exact reproduction and minimal fix; actual executed commands/limits. Final question: can PR-002 be accepted and project proceed to SMS OTP/Outbox/Loyalty stages?
