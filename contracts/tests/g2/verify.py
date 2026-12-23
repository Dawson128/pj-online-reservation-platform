"""Validate G2's closed HTTP/event contracts and real, synthetic-account HTTP evidence.

python contracts/tests/g2/verify.py [--responses /private/output/g2-http-evidence.json]
Install scripts/requirements-contracts.txt first. No network schema lookup is performed.
"""
import argparse
import copy
import json
import re
import sys
from pathlib import Path

ROOT=Path(__file__).resolve().parents[3]
sys.path.insert(0,str(ROOT/'.local/contract-tools'))
from jsonschema import Draft202012Validator,FormatChecker
from referencing import Registry,Resource

parser=argparse.ArgumentParser()
parser.add_argument('--responses',type=Path)
args=parser.parse_args()
api=json.loads((ROOT/'contracts/openapi/g2.yaml').read_text(encoding='utf-8'))
schemas=api['components']['schemas']
http=Draft202012Validator({'components':api['components']},format_checker=FormatChecker())
for schema in schemas.values():
    Draft202012Validator.check_schema(schema)
    if schema.get('type')=='object':
        assert schema.get('additionalProperties') is False
        assert set(schema['properties'])==set(schema['required'])

expected={f'G2-P{i:02}' for i in range(1,8)}|{'G2-P09','G2-P08a','G2-P08b','G2-P08c','G2-P08d','G2-I01','G6-I03b-G2-L03'}
operations={}
for path,methods in api['paths'].items():
    for method,operation in methods.items():
        identity=operation['operationId']
        assert identity not in operations
        operations[identity]=(method,path)
        assert operation['x-reject-unknown-query'] is True
        if method=='post' and path.startswith('/api/'):
            headers={p['name'] for p in operation.get('parameters',[]) if p['in']=='header' and p['required']}
            assert {'Idempotency-Key','X-CSRF-Token'}<=headers
        assert '400' in operation['responses'] and '403' in operation['responses']
assert set(operations)==expected
assert schemas['PendingApplication']['required']==['record','operation']

java=ROOT/'services/approval/modules/g2/src/main/java/cn/edu/campus/approval/g2/api'
source='\n'.join(p.read_text(encoding='utf-8') for p in java.glob('*Controller.java'))
routes=set()
for method,path in re.findall(r'@(Get|Post)Mapping\("([^"\n]+)"\)',source):
    if '{action:decisions|withdraw|terminate}' in path:
        for action in ('decisions','withdraw','terminate'):
            routes.add((method.lower(),path.replace('{action:decisions|withdraw|terminate}',action)))
    else:
        routes.add((method.lower(),path))
assert set(operations.values())==routes,'Documented operations and actual G2 controller routes must agree'

def validator(name):
    return http.evolve(schema={'$ref':'#/components/schemas/'+name})

identifier='00000000-0000-4000-8000-000000000001'
sample={'roomId':identifier,'start':'2026-12-24T10:00:00.000+08:00','end':'2026-12-24T11:00:00Z','purpose':'合成契约申请','attendeeCount':2,'contact':{'name':'合成联系人','value':'qa@example.invalid'}}
v=validator('CreateInput');v.validate(sample)
for field in sample:
    assert not v.is_valid({k:value for k,value in sample.items() if k!=field})
assert not v.is_valid(dict(sample,unexpected=True))
for count in (0,10001,True,'2',1.5):
    assert not v.is_valid(dict(sample,attendeeCount=count))
assert not v.is_valid(dict(sample,start='2026-12-24T10:00+08:00'))
for version in (1,'0','01','-1'):
    assert not validator('ReasonBody').is_valid({'expectedVersion':version,'reason':'合成测试'})
for status in ('APPROVE','CANCELLED','SUCCESS'):
    assert not validator('ApplicationStatus').is_valid(status)
assert validator('Time').is_valid('2026-12-24T10:00:00.000+08:00')
assert not validator('Time').is_valid('2026-12-24T10:00:00Z')
assert not validator('Operation').is_valid({'id':identifier})

event_path=ROOT/'contracts/events/g2/notifications.schema.json'
base_path=ROOT/'contracts/events/g5/IncomingNotificationEvent.schema.json'
events=json.loads(event_path.read_text(encoding='utf-8'))
assert '$id' not in events,'A URN base must not invalidate relative provider references'
assert (event_path.parent/events['allOf'][0]['$ref']).resolve()==base_path
events['$id']=event_path.as_uri()
registry=Registry().with_resource(base_path.as_uri(),Resource.from_contents(json.loads(base_path.read_text(encoding='utf-8'))))
Draft202012Validator.check_schema(events)
consumer=Draft202012Validator(events,registry=registry,format_checker=FormatChecker())
event_examples=json.loads((event_path.parent/'examples.json').read_text(encoding='utf-8'))
assert {e['eventType'] for e in event_examples}=={'ApprovalTaskOpened','ApprovalStatusChanged','AuditRecorded'}
for event in event_examples:
    consumer.validate(event)
    assert event['audit']['id']==event['eventId'] and event['audit']['source']==event['aggregate']
    for field in ('producer','actorId','actorKind','roomId','traceId','operationId'):
        assert event['audit'][field]==event[field]
    assert not consumer.is_valid(dict(event,producer='G4'))
    assert not consumer.is_valid(dict(event,rawContact='private-unregistered-field'))
config=json.loads((ROOT/'contracts/config/g2/config-values.schema.json').read_text(encoding='utf-8'))
c=Draft202012Validator(config);c.validate({'applicationAdvanceDays':14})
assert not c.is_valid({'applicationAdvanceDays':15})

rows=[] if args.responses is None else json.loads(args.responses.read_text(encoding='utf-8-sig'))
if args.responses:
    assert rows,'Actual HTTP evidence must not be empty'
for row in rows:
    op=api['paths'][row['path']][row['method']]
    response=op['responses'][row['status']]
    if '$ref' in response:
        response=api['components']['responses'][response['$ref'].split('/')[-1]]
    schema=response['content']['application/json']['schema']
    http.evolve(schema=schema).validate(row['body'])
    bad=copy.deepcopy(row['body']);bad['rawEvent']={}
    assert not http.evolve(schema=schema).is_valid(bad),'Private/unregistered fields must stay rejected'
    if int(row['status'])>=400:
        code=row['body']['code'];assert code in schemas['Error']['properties']['code']['enum']
print(f'PASS: {len(operations)} G2 HTTP operations, closed DTOs, permission/write headers, negative inputs, {len(event_examples)} synthetic event examples/config references, {len(rows)} actual HTTP responses')
print('Functional tests, browser acceptance, exact-commit CI and human acceptance are recorded separately.')
