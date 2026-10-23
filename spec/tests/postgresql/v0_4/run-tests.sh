#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

if ! command -v docker >/dev/null 2>&1; then
  echo 'ERROR: Install and start Docker Desktop/Engine first: https://docs.docker.com/get-docker/' >&2
  exit 1
fi
if ! docker compose version >/dev/null 2>&1 || ! docker info >/dev/null 2>&1; then
  echo 'ERROR: Docker Compose V2 or running Docker engine is unavailable.' >&2
  exit 1
fi

DB="loyalty_verify_$(date +%s)_$$"
TMP1=$(mktemp)
TMP2=$(mktemp)
trap 'rm -f "$TMP1" "$TMP2"' EXIT

printf '\n[1/6] Starting isolated PostgreSQL 17 container...\n'
docker compose up -d --wait
printf '\n[2/6] Creating dedicated test database %s...\n' "$DB"
docker compose exec -T postgres createdb -U loyalty_test "$DB"
psql_file() {
  docker compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U loyalty_test -d "$DB" < "$1"
}
printf '\n[3/6] Applying v0.3 DDL...\n'
psql_file 01_schema.sql
printf '\n[4/6] Running DDL/immutability/idempotency smoke checks...\n'
psql_file 02_smoke.sql
printf '\n[5/6] Testing two concurrent attempts to spend 80 of 100 points...\n'
psql_file 03_concurrency_fixture.sql
# First worker acquires the account row lock and holds it for 2 seconds.
psql_file 04_worker_1.sql >"$TMP1" 2>&1 &
pid1=$!
locked=0
for i in $(seq 1 80); do
  if grep -q 'LOCK_ACQUIRED' "$TMP1"; then locked=1; break; fi
  if ! kill -0 "$pid1" 2>/dev/null; then break; fi
  sleep 0.1
done
if [[ "$locked" -ne 1 ]]; then
  echo 'Worker 1 did not acquire lock:' >&2
  cat "$TMP1" >&2
  wait "$pid1" || true
  exit 1
fi
psql_file 05_worker_2.sql >"$TMP2" 2>&1 &
pid2=$!
if ! wait "$pid1"; then
  echo 'Worker 1 failed:' >&2; cat "$TMP1" >&2; exit 1
fi
if ! wait "$pid2"; then
  echo 'Worker 2 failed:' >&2; cat "$TMP2" >&2; exit 1
fi
cat "$TMP1"
cat "$TMP2"
psql_file 06_concurrency_assert.sql
printf '\n[6/6] All executed PostgreSQL checks passed. Removing test database...\n'
docker compose exec -T postgres dropdb -U loyalty_test "$DB"
echo 'PASS: SQL smoke checks + 2-worker spend check.'
echo 'To stop this dedicated test container: docker compose down'
echo 'To also delete ONLY this testkit Docker volume: docker compose down -v'
