"""Run from repository root after installing scripts/requirements-contracts.txt."""
import json
import re
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource

contracts = Path(__file__).resolve().parents[2]
root = contracts.parent
java = root / "services/reservation/modules/g1/src/main/java/cn/edu/campus/reservation/g1"
api = yaml.safe_load((contracts / "openapi/g1/openapi.yaml").read_text())
schemas = api["components"]["schemas"]
checker = FormatChecker()
http = Draft202012Validator({"components": api["components"]}, format_checker=checker)


def check(schema, sample):
    Draft202012Validator.check_schema(schema)
    validator = http.evolve(schema=schema)
    validator.validate(sample)
    if isinstance(sample, dict):
        assert not validator.is_valid(dict(sample, unexpected=True))
        for field in sample:
            assert not validator.is_valid({k: v for k, v in sample.items() if k != field}), field


def check_media(spec):
    media = spec["content"]["application/json"]
    check(media["schema"], media["example"])
    return media["example"]


controllers = "\n".join(f.read_text() for f in (java / "http").glob("*Controller.java"))
routes = {(method.lower(), path) for method, mapping in
          re.findall(r"@(Get|Post)Mapping\(([^)]+)\)", controllers)
          for path in re.findall(r'"([^"]+)"', mapping)}
# Ensure stable IDs still map to the normative methods, not just any registered path.
baseline = (root / "需求与技术文档/技术文档v2.md").read_text()
endpoints = {key: (method.lower(), path) for key, method, path in
             re.findall(r"\*\*(G1-[PI]\d\d) [^\x60\n]*\x60(GET|POST) ([^\x60]+)\x60", baseline)}
endpoints["G1-P18"] = ("get", "/api/m1/statistics/basis")
endpoints["G6-I03a"] = ("get", "/internal/outbox-references/{id}")
local = (contracts / "local/g1.md").read_text()
operations = (java / "application/ReservationOperations.java").read_text()
for port, methods in {"04": ["scan", "get", "undelivered"], "05": ["retry"], "09": ["outbox"]}.items():
    assert f"G1-L{port}" in local
    for method in methods:
        assert f" {method}(" in operations and f"operations.{method}(" in controllers
# Both owner cursors are consumed by the aggregation path; the old first-page helpers cannot supply totals.
for method in ("scan", "undelivered"):
    assert f"resources.{method}(" in controllers and f"`{method}(" in local
assert "operations.list(" not in controllers and "operations.listOutbox(" not in controllers
examples = {}
for path, methods in api["paths"].items():
    for method, op in methods.items():
        key = op["operationId"]
        assert endpoints[key] == (method, path) and (method, path) in routes and key not in examples, key
        params = {p["name"]: p for p in op["parameters"]}
        assert len(params) == len(op["parameters"])
        assert ("id" in params) == ("{id}" in path)
        for p in params.values():
            if "example" in p:
                check(p["schema"], p["example"])
            elif p["required"]:
                assert p["name"] in ("X-CSRF-Token", "X-Actor-Session")
        if method == "post":
            assert all(params[k]["required"] for k in ("X-CSRF-Token", "Idempotency-Key"))
            check_media(op["requestBody"])
        if path.startswith("/internal"):
            assert op["security"] == [{"G6": []}]
        else:
            assert "401" in op["responses"]
        assert {"400", "403"} <= op["responses"].keys()
        examples[key] = {}
        for status, response in op["responses"].items():
            if "$ref" in response:
                response = api["components"]["responses"][response["$ref"].split("/")[-1]]
            sample = check_media(response)
            examples[key][status] = sample["data"] if status.startswith("2") else sample["code"]
        assert any(k.startswith("2") for k in examples[key])

assert set(examples) == {f"G1-P{i:02d}" for i in range(1, 19)} | {"G1-I01", "G6-I03a"}
assert examples["G1-P03"]["201"]["id"] == examples["G1-P03"]["200"]["id"]
assert examples["G1-P10"]["201"]["id"] == examples["G1-P10"]["200"]["id"]
assert examples["G1-P03"]["409"] == "RESOURCE_CONFLICT"
assert examples["G1-P07"]["422"] == "CODE_INVALID"
assert examples["G1-P15"]["200"]["rows"]["items"][0]["occupancyRate"] is None
pending = examples["G1-P10"]["201"]
kept = examples["G1-P13"]["200"]
assert pending["status"] == "PENDING" and pending["id"] == kept["id"]
assert pending["reservation"]["checkinDeadline"] == pending["violation"]["occurredAt"] < pending["createdAt"]
assert kept["status"] == "KEPT" and pending["createdAt"] < kept["decidedAt"]
assert kept["evidence"][0]["id"] == pending["reservation"]["id"]
assert not http.evolve(schema=schemas["Reservation"]).is_valid(dict(pending["reservation"], version=1))
assert not http.evolve(schema=schemas["Appeal"]).is_valid(dict(kept, status="KEEP"))

# Resolve the same closed schema and registry that maintenance packages for G6 EventIntake.
events = contracts / "events"
base = events / "g5/IncomingNotificationEvent.schema.json"
registry = json.loads((events / "g5/notification-registry.json").read_text())
schema = json.loads((events / "g1/notifications.schema.json").read_text())
assert (events / "g1" / schema["$ref"]).resolve() == base
schema["$id"] = (events / "g1/notifications.schema.json").as_uri()
resources = Registry().with_resource(base.as_uri(), Resource.from_contents(json.loads(base.read_text())))
consumer = Draft202012Validator(schema, registry=resources, format_checker=checker)
samples = json.loads((events / "g1/examples.json").read_text())
assert [schema["x-eventIds"][e["eventType"]] for e in samples] == [f"G1-E0{i}" for i in range(1, 6)]
assert set(schema["x-eventIds"]) == {k for k, v in registry.items() if v["producer"] == "G1"}


def accepts(e):
    if not consumer.is_valid(e):
        return False
    audit = e["audit"]
    source_key = registry[e["eventType"]]["sourceKey"]
    return (audit["id"] == e["eventId"] and audit["source"] == e["aggregate"]
            and e["aggregate"]["id"] == e["payload"][source_key]
            and audit["result"] == "SUCCESS" and audit["scopeKind"] == "ROOM"
            and (e["actorId"] is None) == (e["actorKind"] == "SYSTEM")
            and all(e[k] == audit[k] for k in ("producer", "actorId", "actorKind", "roomId", "operationId", "traceId")))


for event in samples:
    consumer.validate(event)
    assert accepts(event)
    for field in event["payload"]:
        assert not accepts(dict(event, payload={k: v for k, v in event["payload"].items() if k != field}))
    assert not accepts(dict(event, payload=dict(event["payload"], recipientId=event["eventId"])))
    assert not accepts(dict(event, payload=dict(event["payload"], reservationId=event["eventId"])))
    assert not accepts(dict(event, audit=dict(event["audit"], traceId=event["eventId"])))
    assert not accepts(dict(event, aggregateVersion=1))
print("G1 contracts passed: 18 public operations, 2 internal operations, 5 events")


# Basis is a strict privacy projection, with a decimal-string version and room scope query.
basis_op = api["paths"]["/api/m1/statistics/basis"]["get"]
assert {p["name"] for p in basis_op["parameters"] if p["required"]} == {"roomId", "date"}
assert set(schemas["StatisticBasisSlice"]["properties"]) == {"seatId", "from", "to", "open", "sourceType", "sourceId", "active", "version", "measuredFrom", "measuredTo", "checkinDeadlineApplied"}
slice_sample = {"seatId": "00000000-0000-0000-0000-000000000001", "from": "2026-10-24T09:00:00+08:00", "to": "2026-10-24T10:00:00+08:00", "open": False, "sourceType": "PERSONAL", "sourceId": "00000000-0000-0000-0000-000000000002", "active": True, "version": "1", "measuredFrom": "2026-10-24T09:00:00+08:00", "measuredTo": "2026-10-24T09:15:00+08:00", "checkinDeadlineApplied": True}
check(schemas["StatisticBasisSlice"], slice_sample)
assert not http.evolve(schema=schemas["StatisticBasisSlice"]).is_valid(dict(slice_sample, version=1))
assert not http.evolve(schema=schemas["StatisticBasisSlice"]).is_valid(dict(slice_sample, userId=slice_sample["seatId"]))
