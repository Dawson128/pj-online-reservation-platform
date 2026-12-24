"""Validate G3's closed HTTP/event contracts.

python contracts/tests/g3/verify.py
Install scripts/requirements-contracts.txt first. No network schema lookup is performed.
"""
import argparse
import copy
import json
import re
import sys
from pathlib import Path

parser=argparse.ArgumentParser()
parser.add_argument('--responses',type=Path)
args=parser.parse_args()
ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / ".local/contract-tools"))
from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource

api = json.loads((ROOT / "contracts/openapi/g3.yaml").read_text(encoding="utf-8"))
schemas = api["components"]["schemas"]
http = Draft202012Validator({"components": api["components"]}, format_checker=FormatChecker())
for schema in schemas.values():
    Draft202012Validator.check_schema(schema)

expected = {f"G3-P{i:02}" for i in range(1, 14)} | {"G3-P14a", "G3-P14b", "G3-P14c", "G3-P14d"}
operations = {}
for path, methods in api["paths"].items():
    for method, operation in methods.items():
        identity = operation["operationId"]
        assert identity not in operations
        operations[identity] = (method, path)
        assert operation["x-reject-unknown-query"] is True
        if method == "post" and path.startswith("/api/"):
            headers = {p["name"] for p in operation.get("parameters", []) if p["in"] == "header" and p["required"]}
            assert {"Idempotency-Key", "X-CSRF-Token"} <= headers
        assert "400" in operation["responses"] or "403" in operation["responses"] or "404" in operation["responses"] or "409" in operation["responses"]
assert set(operations) == expected

java = ROOT / "services/maintenance/modules/g3/src/main/java/cn/edu/campus/maintenance/g3/api"
source = "\n".join(p.read_text(encoding="utf-8") for p in java.glob("*Controller.java"))
routes = set()
for method, path in re.findall(r'@(Get|Post)Mapping\("([^"\n]+)"\)', source):
    if "{action:cancel|close|assign|start|progress|complete|acceptance|evaluation}" in path:
        for action in ("cancel", "close", "assign", "start", "progress", "complete", "acceptance", "evaluation"):
            routes.add((method.lower(), path.replace("{action:cancel|close|assign|start|progress|complete|acceptance|evaluation}", action)))
    elif path.startswith("/api/"):
        routes.add((method.lower(), path))
assert set(operations.values()) == routes, "Documented operations and actual G3 controller routes must agree"

def validator(name):
    return http.evolve(schema={"$ref": "#/components/schemas/" + name})

identifier = "00000000-0000-4000-8000-000000000001"
sample = {
    "roomId": identifier,
    "category": "ELECTRICITY",
    "description": "插座松动",
    "contact": {"name": "合成联系人", "value": "qa@example.invalid"},
}
validator("CreateInput").validate(sample)
assert not validator("CreateInput").is_valid({k: v for k, v in sample.items() if k != "description"})
assert not validator("CreateInput").is_valid(dict(sample, unexpected=True))
assert not validator("CreateInput").is_valid(dict(sample, category="WATER"))
for version in (1, "0", "01", "-1"):
    assert not validator("ReasonBody").is_valid({"expectedVersion": version, "reason": "合成测试"})
assert validator("WorkStatus").is_valid("STARTING")
assert not validator("WorkStatus").is_valid("DONE")
assert not validator("EvaluationBody").is_valid({"score": 0})
assert validator("EvaluationBody").is_valid({"score": 5})

event_path = ROOT / "contracts/events/g3/notifications.schema.json"
base_path = ROOT / "contracts/events/g5/IncomingNotificationEvent.schema.json"
events = json.loads(event_path.read_text(encoding="utf-8"))
assert (event_path.parent / events["allOf"][0]["$ref"]).resolve() == base_path
events["$id"] = event_path.as_uri()
registry = Registry().with_resource(base_path.as_uri(), Resource.from_contents(json.loads(base_path.read_text(encoding="utf-8"))))
Draft202012Validator.check_schema(events)
consumer = Draft202012Validator(events, registry=registry, format_checker=FormatChecker())
event_examples = json.loads((event_path.parent / "examples.json").read_text(encoding="utf-8"))
assert {e["eventType"] for e in event_examples} == {"WorkOrderAssigned"}
for event in event_examples:
    consumer.validate(event)
    assert event["audit"]["id"] == event["eventId"] and event["audit"]["source"] == event["aggregate"]
    assert not consumer.is_valid(dict(event, producer="G2"))
print(f"PASS: {len(operations)} G3 HTTP operations, closed write DTOs, permission/write headers, negative inputs, {len(event_examples)} synthetic event examples")
print("G3-P14 public m3 paths are aggregated by G3 from owner ports.")

rows=[] if args.responses is None else json.loads(args.responses.read_text(encoding='utf-8-sig'))
if args.responses:
    assert rows,'Actual G3 HTTP evidence must not be empty'
    covered={(row['method'],row['path']) for row in rows}
    assert set(operations.values())<=covered,'Every G3 operation must be exercised through its actual HTTP route'
for row in rows:
    operation=api['paths'][row['path']][row['method']]
    response=operation['responses'][row['status']]
    if '$ref' in response:response=api['components']['responses'][response['$ref'].split('/')[-1]]
    schema=response['content']['application/json']['schema']
    http.evolve(schema=schema).validate(row['body'])
    bad=copy.deepcopy(row['body']);bad['rawEvent']={}
    assert not http.evolve(schema=schema).is_valid(bad),'Unregistered/private response fields must be rejected'
assert not validator('WorkOrder').is_valid({'id':identifier})
assert not validator('Operation').is_valid({'id':identifier})
print(f'PASS: {len(rows)} real G3 HTTP responses validated against closed response contracts')
