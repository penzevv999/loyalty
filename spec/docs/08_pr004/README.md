# PR-004 · Loyalty Engine DDL

**Stage:** 004-A → 004-D. **Status:** architect-reviewed candidate, NOT yet executed by Cursor.

This stage ports **seven** ERD-02 v1.0 Loyalty tables and its database triggers into the already accepted V1+V2+V3 repository. It is a migration and database-test PR, not the Loyalty Engine implementation. Source SQL in the old `V1__init_loyalty_schema.sql` was an **unapplied candidate** and must never be put on the runtime Flyway classpath under the V1 name.

### Read in order

1. `00_SCOPE_AND_DECISIONS.md`
2. `01_DATABASE_AND_INTEGRATION.md`
3. `02_IMMUTABILITY_AND_PROJECTIONS.md`
4. `03_TRANSACTION_BOUNDARIES.md`
5. `04_ACCEPTANCE_MATRIX.md`
6. `05_EXECUTION_AND_GATES.md`
7. `CODEX_REVIEW_PR004.md` (for independent reviewer)

Candidate location: `spec/db/migration-candidate/V4__loyalty_engine.sql`. SQL catalog probe: `spec/tests/postgresql/pr004/01_catalog_probe.sql`.
