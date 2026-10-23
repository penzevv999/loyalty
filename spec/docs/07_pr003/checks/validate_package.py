#!/usr/bin/env python3
"""Static consistency checks for architectural handoff, not a PostgreSQL migration test."""
from pathlib import Path
import json, re, hashlib, sys

root = Path(__file__).resolve().parents[4]
needed = [
    'README_PR003.md', 'CURSOR_PR003_TASK.md', 'spec/AGENTS.md',
    'spec/db/migration-candidate/V3__infrastructure_outbox.sql',
    'spec/docs/07_pr003/README.md',
    'spec/docs/07_pr003/docs/00_SCOPE_DECISIONS.md',
    'spec/docs/07_pr003/docs/01_EVENT_MODEL.md',
    'spec/docs/07_pr003/docs/02_CLAIM_RETRY_FENCING.md',
    'spec/docs/07_pr003/docs/03_WORKER_ARCHITECTURE.md',
    'spec/docs/07_pr003/docs/04_OPERATIONS.md',
    'spec/docs/07_pr003/docs/05_ACCEPTANCE.md',
    'spec/docs/07_pr003/docs/06_IMPLEMENTATION_PLAN.md',
    'spec/docs/07_pr003/docs/CODEX_REVIEW_PR003.md',
    'spec/docs/07_pr003/contracts/outbox-event-envelope-v1.schema.json',
    'spec/docs/07_pr003/diagrams/outbox-state-machine.mmd',
    'spec/docs/07_pr003/diagrams/outbox-sequence.mmd',
]
for x in needed:
    assert (root/x).is_file(), f'Missing: {x}'

schema = json.loads((root/needed[-3]).read_text(encoding='utf-8'))
import jsonschema
jsonschema.Draft202012Validator.check_schema(schema)
assert {'eventId','eventType','schemaVersion','payload','aggregateId'} <= set(schema['required'])

sql = (root/needed[3]).read_text(encoding='utf-8')
assert len(re.findall(r'CREATE\s+TABLE\b', sql, flags=re.I)) == 1
assert len(re.findall(r'CREATE\s+INDEX\b', sql, flags=re.I)) == 3
assert re.search(r'CREATE TABLE infrastructure\.outbox_event', sql)
assert 'CREATE TRIGGER trg_outbox_guard_envelope' in sql
assert 'CREATE FUNCTION infrastructure.guard_outbox_envelope' in sql
assert not re.search(r'\bCREATE\s+TABLE\s+(loyalty|wallet|billing)\.',sql,re.I)
assert not re.search(r'CREATE\s+TABLE\s+infrastructure\.audit_event',sql,re.I)
for col in ['lease_token','lease_owner','lease_until','dead_at','published_at',
            'next_attempt_at','attempt_count','last_error_code','payload','schema_version']:
    assert re.search(r'^\s*'+col+r'\s+',sql,re.M),col

accept = (root/'spec/docs/07_pr003/docs/05_ACCEPTANCE.md').read_text(encoding='utf-8')
nums = re.findall(r'\|\s*(OBX-\d{2})\s*\|', accept)
assert nums == [f'OBX-{i:02d}' for i in range(1,33)], nums

claim = (root/'spec/docs/07_pr003/docs/02_CLAIM_RETRY_FENCING.md').read_text(encoding='utf-8')
for fragment in ['SKIP LOCKED', 'lease_token = :lease_token',
                 'lease_until > clock_timestamp()', 'last_error_code',
                 'LEASE_EXPIRED_MAX_ATTEMPTS', 'AND (lease_until IS NULL OR lease_until <= clock_timestamp())']:
    assert fragment in claim, fragment

manifest = {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(root.rglob('*')) if p.is_file() and p.name != 'MANIFEST.sha256.json'}
print('PASS: package files', len(manifest), '| acceptance scenarios',len(nums),
      '| SQL tables',1,'| indexes',3, '| JSON Schema valid')
if '--write-manifest' in sys.argv:
    (root/'MANIFEST.sha256.json').write_text(json.dumps(manifest,indent=2,ensure_ascii=False)+'\n',encoding='utf-8')
    print('Wrote manifest')
else:
    m = root/'MANIFEST.sha256.json'
    if m.exists():
        assert json.loads(m.read_text(encoding='utf-8')) == manifest, 'manifest mismatch'
        print('PASS: SHA-256 manifest')
