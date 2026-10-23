#!/usr/bin/env python3
"""Static validation only; this is NOT a PostgreSQL/Flyway integration test."""
from __future__ import annotations
import re
from pathlib import Path

package = Path(__file__).resolve().parent.parent
repo = package.parents[2]  # <repo>/spec/docs/06_pr002 -> <repo>
sql = repo / 'spec/db/migration-candidate/V2__identity_organizations_customers.sql'
api = package / 'contracts/pr002-openapi.yaml'
required = [
    package / 'README.md',
    package / 'docs/00_SCOPE_AND_DECISIONS.md',
    package / 'docs/01_DOMAIN_ERD.md',
    package / 'docs/02_SECURITY.md',
    package / 'docs/03_TRANSACTIONS.md',
    package / 'docs/04_API.md',
    package / 'docs/05_ACCEPTANCE_TESTS.md',
    package / 'docs/06_INTEGRATION_AND_GATES.md',
    package / 'docs/CODEX_REVIEW_PR002.md',
    package / 'diagrams/erd-pr002.mmd', api, sql,
    repo / 'CURSOR_PR002_TASK.md',
]
for p in required:
    assert p.exists(), f'Missing {p}'
s = sql.read_text(encoding='utf-8')
assert s.count('CREATE TABLE ') == 13, 'Expected exactly 13 new tables'
for schema, n in [('identity',5),('organizations',5),('customers',2),('infrastructure',1)]:
    assert len(re.findall(r'CREATE TABLE '+schema+r'\.',s))==n,(schema,n)
assert 'CREATE TABLE infrastructure.outbox_event' not in s
assert 'CREATE TABLE loyalty.' not in s
assert not re.search(r'UNIQUE\s*\(\s*inn\s*\)',s,re.I)
assert 'REFERENCES organizations.location(organization_id, id)' in s
assert 'REFERENCES organizations.location (organization_id,id)' in s
assert 'reject_audit_mutation' in s
assert 'phone_crypto_key_version IS NOT NULL' in s
assert re.search(r'ALTER TABLE identity\.admin_grant ADD CONSTRAINT fk_admin_grant_organization',s)
# Basic paren balance excluding comments, strings and PostgreSQL function dollar-quote.
def check_sql_parentheses(txt: str) -> None:
    depth=0; i=0; state='code'
    while i<len(txt):
        c=txt[i]
        if state=='code':
            if txt.startswith('--',i): state='comment'; i+=2; continue
            if txt.startswith('$$',i): state='dollar'; i+=2; continue
            if c=="'": state='str'; i+=1; continue
            if c=='(' : depth+=1
            if c==')' : depth-=1; assert depth>=0,'Extra closing parenthesis'
        elif state=='comment':
            if c=='\n': state='code'
        elif state=='dollar':
            if txt.startswith('$$',i): state='code'; i+=2; continue
        elif state=='str':
            if txt.startswith("''",i): i+=2;continue
            if c=="'":state='code'
        i+=1
    assert depth==0, f'Unbalanced parenthesis count {depth}'
    assert state in ('code','comment'),f'Unterminated SQL token: {state}'
check_sql_parentheses(s)
try:
    import yaml
except ImportError:
    print('WARNING: PyYAML missing, skipping OpenAPI refs validation')
else:
    obj=yaml.safe_load(api.read_text(encoding='utf-8'))
    assert obj['openapi']=='3.1.0'
    ops=[]
    def refs(node):
        if isinstance(node, dict):
            if '$ref' in node:
                r=node['$ref'];assert r.startswith('#/'),r
                target=obj
                for part in r[2:].split('/'):
                    target=target[part.replace('~1','/').replace('~0','~')]
            for v in node.values():refs(v)
        elif isinstance(node,list):
            for v in node:refs(v)
    refs(obj)
    for path,methods in obj['paths'].items():
        for meth,op in methods.items():
            if meth not in {'get','post','put','delete','patch'}:continue
            ops.append(op['operationId'])
            if path.startswith('/organizations') or path.startswith('/platform'):
                if op['operationId']!='applyForOrganization' and op['operationId']!='getOwnOrganization':
                    assert op.get('security')==[{'StaffBearer':[],'AdminGrant':[]}],(path,meth)
    assert len(ops)==18 and len(set(ops))==18,ops
    assert not any('customers' in p for p in obj['paths'])
    print(f'PASS OpenAPI {len(obj["paths"])} paths, {len(ops)} operations, all $ref resolvable')
print('PASS SQL candidate structural checks: 13 tables, tenant FKs, no Loyalty/Outbox, balanced statements')
print('WARNING: SQL still requires actual PostgreSQL 17 + Flyway execution by Cursor')
