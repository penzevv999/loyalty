#!/usr/bin/env python3
"""Static, read-only PR004 package checks; not a PostgreSQL/Flyway substitute."""
from pathlib import Path
import hashlib, re, sys

root = Path(__file__).resolve().parents[4]
sql_path = root/'spec/db/migration-candidate/V4__loyalty_engine.sql'
assert sql_path.is_file(), sql_path
sql = sql_path.read_text(encoding='utf-8')
tables = re.findall(r'(?im)^CREATE TABLE\s+loyalty\.(\w+)\s*\(', sql)
expected = {'program_version','account','operation','points_lot','stamp_cycle','reward','ledger_entry'}
assert len(tables) == 7 and set(tables) == expected, tables
assert not re.search(r'(?im)^\s*CREATE TABLE\s+infrastructure\.',sql)
assert len(re.findall(r'(?im)^ALTER TABLE loyalty\.\w+\s+ADD CONSTRAINT fk_loyalty_', sql)) == 5
for obj in ('fn_immutable_history','fn_projection_identity_guard','fn_operation_guard','fn_apply_ledger_entry'):
    assert f'CREATE OR REPLACE FUNCTION loyalty.{obj}' in sql
for trig in ('trg_program_version_immutable','trg_ledger_immutable','trg_operation_guard',
             'trg_points_lot_identity','trg_stamp_cycle_identity','trg_reward_identity','trg_apply_ledger_entry'):
    assert f'CREATE TRIGGER {trig}' in sql
assert 'FOR UPDATE SKIP LOCKED' not in sql  # delivery belongs to V3, not Loyalty DDL
assert not re.search(r'(?im)^\s*(BEGIN|COMMIT)\s*;',sql)
assert all(c in sql for c in ('REFERENCES customers.membership (organization_id, id)',
                             'REFERENCES organizations.location (organization_id, id)',
                             'REFERENCES identity.staff_user (id)'))
mat=(root/'spec/docs/08_pr004/docs/04_ACCEPTANCE_MATRIX.md').read_text()
ids=re.findall(r'^\| (LDB-\d{2}) \|',mat,re.M)
assert ids==[f'LDB-{i:02d}' for i in range(1,45)], ids
print('Static PR004 candidate: PASS')
print('Seven Loyalty tables, 5 V2 FKs, 7 guards/triggers, one V4 candidate, 44 acceptance items')
print('V4 sha256:', hashlib.sha256(sql_path.read_bytes()).hexdigest())
