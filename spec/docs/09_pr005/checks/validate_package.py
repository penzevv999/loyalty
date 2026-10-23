#!/usr/bin/env python3
"""Static handoff integrity, not runtime acceptance."""
from pathlib import Path
import json,re,hashlib,sys
root=Path(__file__).resolve().parents[4]
manifest=root/'MANIFEST_SHA256.json'
assert manifest.is_file()
expected=json.loads(manifest.read_text())
for name,digest in expected.items():
    p=root/name
    assert p.is_file(),name
    assert hashlib.sha256(p.read_bytes()).hexdigest()==digest,name
assert len([x for x in expected if x.startswith('spec/docs/09_pr005/docs/')])==10
m=(root/'spec/docs/09_pr005/docs/06_ACCEPTANCE_MATRIX.md').read_text()
assert set(map(int,re.findall(r'\| LCR-(\d+) \|',m)))==set(range(1,49))
js=json.loads((root/'spec/docs/09_pr005/contracts/loyalty-rules-v1.schema.json').read_text())
assert js['oneOf'] and len(js['oneOf'])==2
assert 'loyalty.operation.completed' in (root/'spec/docs/09_pr005/docs/02_TRANSACTIONS_AND_IDEMPOTENCY.md').read_text()
assert 'clock_timestamp()' in (root/'spec/docs/09_pr005/docs/03_POINTS_ALGORITHM.md').read_text()
assert '08_CORRECTIONS_AND_TRACEABILITY' in (root/'README_PR005.md').read_text()
print('PASS: hashes, 10 docs, LCR-01..48, JSON schema, V3 event strings, post-lock DB time')
