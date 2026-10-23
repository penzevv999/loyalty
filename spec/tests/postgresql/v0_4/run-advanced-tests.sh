#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if ! command -v docker >/dev/null 2>&1; then
  echo 'ERROR: Docker CLI not found.' >&2; exit 1
fi
if ! docker compose version >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  echo 'ERROR: Start Docker Desktop and verify Compose V2.' >&2; exit 1
fi

DB="loyalty_advanced_$(date +%s)_$$"
TMP1=$(mktemp); TMP2=$(mktemp)
trap 'rm -f "$TMP1" "$TMP2"' EXIT

psql_file(){ docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U loyalty_test -d "$DB" < "$1"; }

printf '\n[1/5] Ensuring isolated PostgreSQL 17 container is healthy...\n'
docker compose up -d --wait
printf '\n[2/5] Creating fresh test database %s...\n' "$DB"
docker compose exec -T postgres createdb -U loyalty_test "$DB"
printf '\n[3/5] Applying unchanged v0.3 DDL and testing 6 advanced scenarios...\n'
psql_file 01_schema.sql
psql_file 07_advanced_cases.sql
printf '\n[4/5] Testing two competing FULL transactions: account + lot + ledger + Outbox...\n'
psql_file 08_full_concurrency_fixture.sql
psql_file 09_full_worker_1.sql > "$TMP1" 2>&1 & pid1=$!
locked=0
for _ in $(seq 1 80); do
  if grep -q LOCK_ACQUIRED "$TMP1"; then locked=1; break; fi
  if ! kill -0 "$pid1" 2>/dev/null; then break; fi
  sleep 0.1
done
if [[ "$locked" -ne 1 ]]; then
  echo 'Worker 1 failed to acquire lock' >&2; cat "$TMP1" >&2
  wait "$pid1" || true; exit 1
fi
psql_file 10_full_worker_2.sql > "$TMP2" 2>&1 & pid2=$!
if ! wait "$pid1"; then
  echo 'Worker 1 failed' >&2; cat "$TMP1" >&2; exit 1
fi
if ! wait "$pid2"; then
  echo 'Worker 2 failed' >&2; cat "$TMP2" >&2; exit 1
fi
cat "$TMP1" "$TMP2"
psql_file 11_full_concurrency_assert.sql
printf '\n[5/5] Dropping temporary test DB...\n'
docker compose exec -T postgres dropdb -U loyalty_test "$DB"
printf '\nPASS: 7 advanced PostgreSQL scenarios (v0.3 DDL)\n'
echo 'Container stays running; stop with docker compose down.'
echo 'The SQL business logic is TEST-ONLY; this does not validate the final Java/Kotlin service.'
