"""Offline structural checks; not a full OpenAPI compliance validator or a running backend test."""
from pathlib import Path
import json, re
import yaml
from jsonschema import Draft202012Validator
p=Path(__file__).resolve().parent
spec=yaml.safe_load((p/'api-01-loyalty-openapi.yaml').read_text(encoding='utf-8'))
assert spec['openapi']=='3.1.0'
assert len(spec['paths'])==7
schemas=spec['components']['schemas']
params=spec['components']['parameters']
ops=[]
for path, methods in spec['paths'].items():
    for method, v in methods.items():
        assert method in {'post','get'}
        assert v['operationId'] not in ops
        ops.append(v['operationId'])
        for pp in v.get('parameters',[]):
            assert pp['$ref'].split('/')[-1] in params
        for status, r in v['responses'].items():
            assert str(status).isdigit()
for name, schema in schemas.items():
    Draft202012Validator.check_schema(schema)
    for r in re.findall(r'#/components/schemas/([A-Za-z0-9]+)',str(schema)):
        assert r in schemas, (name,r)
case_map={'01-resolve-card.request.json':'ResolveCardRequest','02-create-points-purchase.request.json':'PurchaseRequest','03-create-points-purchase.response.json':'OperationResult','04-create-stamp-purchase.request.json':'PurchaseRequest','05-redeem-rewards.request.json':'RewardRedeemRequest','06-cancel-as-admin.request.json':'CancelRequest','07-request-status.request.json':'RequestStatusRequest','08-409-idempotency.error.json':'Error'}
from jsonschema import RefResolver
resolver=RefResolver.from_schema(spec)
for filename, name in case_map.items():
    payload=json.loads((p/'examples'/filename).read_text(encoding='utf-8'))
    Draft202012Validator(schemas[name],resolver=resolver).validate(payload)
# Ensure contract rejects critical malformed requests.
for invalid in ({'memberContextToken':'ok','grossAmountKopeks':-1,'paidCoffeeUnits':1},{'memberContextToken':'ok','grossAmountKopeks':50000},{'memberContextToken':'ok','grossAmountKopeks':50000,'paidCoffeeUnits':0,'rewardIds':['00000000-0000-0000-0000-000000000001']*2}):
    assert list(Draft202012Validator(schemas['PurchaseRequest'],resolver=resolver).iter_errors(invalid))
print(f'PASS: YAML parsed, {len(spec["paths"])} paths, {len(ops)} operations, {len(schemas)} schemas, {len(case_map)} JSON examples; basic JSON Schema validation passed.')
print('LIMIT: no full OpenAPI compliance check, no HTTP/Java server, no PostgreSQL tests.')
