#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if ! command -v docker >/dev/null 2>&1; then echo 'ERROR: install Docker Desktop.' >&2; exit 1; fi
if ! docker compose version >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  echo 'ERROR: start Docker Desktop with Compose V2.' >&2; exit 1
fi
DB="loyalty_final_$(date +%s)_$$"
echo "[1/4] Starting isolated PostgreSQL 17..."
docker compose up -d --wait
echo "[2/4] Creating temporary database ${DB}..."
docker compose exec -T postgres createdb -U loyalty_test "$DB"
echo "[3/4] Applying unchanged ERD-02 v0.3 and final test scenarios..."
docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U loyalty_test -d "$DB" < 01_schema.sql
docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U loyalty_test -d "$DB" < 02_final_cases.sql
echo "[4/4] Removing temporary database ${DB}..."
docker compose exec -T postgres dropdb -U loyalty_test "$DB"
echo 'PASS: FIN-01..FIN-05 verified on PostgreSQL 17 (test-only business algorithms).'
echo 'This is NOT a production verification of Java/Kotlin service or a proof of every reversal path.'
echo 'Container stays running; stop this dedicated project with docker compose down.'
