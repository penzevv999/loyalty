# Loyalty Engine v0.3 — PostgreSQL testkit

This **development-only** project starts a dedicated PostgreSQL 17 container, creates a fresh throwaway database, executes the unverified v0.3 migration and smoke tests, then runs two concurrent psql sessions trying to spend 80 of 100 points.

## Prerequisite

- Docker Desktop (macOS/Windows) or Docker Engine with Compose V2 (Linux); Docker daemon running.
- An internet connection on first run to pull the official `postgres:17` image.
- No PostgreSQL installation, Python packages, Java or exposed TCP database port required.

## Run

Unzip and in a terminal:

```bash
cd loyalty_postgresql_testkit
bash run-tests.sh
```

Expected final line: `PASS: SQL smoke checks + 2-worker spend check.`

Test database is dropped after success. On failure, it remains for inspection; the name is printed in the output. The dedicated Docker container/volume stays until you run:

```bash
docker compose down
```

To also delete the **test-only** volume, run `docker compose down -v` **inside this project directory only**. Do not run these destructive commands in any work/production Compose project.

## What is and is not tested

- **Tested when run**: executing DDL against PostgreSQL, basic account/lot projection, rejection of UPDATE on immutable records, immutable lot dates, idempotency unique index, ledger sequence guards, and a synchronized two-session account-lock spend test.
- **Not tested**: business-service APIs, cashbacks as Java code, true distributed idempotency with application retry, full Wallet/OTP, comprehensive FEFO, complex cancellation/expiry/debt causality, multi-tenant cross-domain foreign keys, recovery/backup or performance under load.
- The v0.3 SQL is a **candidate** and may fail; if it does, keep the full error output. A passing test does **not** make it production ready.
- v0.3 omits Customer/Location real FKs until their schemas are integrated. Test fixtures use synthetic UUIDs without customer records.
