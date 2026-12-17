"""Local disposable stack only. Run after demo.sql + due.sql with no other writers.
See cases.md for order. Use api_matrix_clock.py for fixed-time check-in. Stop the isolated
stack afterwards. Only status, trace IDs and digests are logged, never request bodies.
"""
from flow import business_snapshot, call, login, params, passed, period, uid
from datetime import datetime, timedelta, timezone
from hashlib import sha256
from pathlib import Path
from urllib import request, error
import os
import json
import re

TZ = timezone(timedelta(hours=8))


def setup(script):
    assert re.fullmatch("g1verify[0-9]+", os.environ["COMPOSE_PROJECT_NAME"])
    for path in [Path(script), Path(__file__), Path(__file__).with_name("flow.py"), Path("infra/test/g1/snapshot.sql")]:
        print(path.name, sha256(path.read_bytes()).hexdigest())
    print("START", datetime.now(TZ).isoformat(), business_snapshot().decode().splitlines()[-1])


def http(path, who, body=None, status=200, code=None, key=None, method=None, m=1,
         hidden=(), replay=None, no_store=False):
    headers = {"Content-Type": "application/json", **who}
    if body is not None and not path.startswith("auth/"):
        headers["Idempotency-Key"] = key or uid()
    target = "http://127.0.0.1:%d/api/m%d/" % (int(os.environ[f"G1_TEST_M{m}_PORT"]), m)
    req = request.Request(target + path, headers=headers, method=method,
                          data=None if body is None else json.dumps(body).encode())
    try:
        response = request.urlopen(req, timeout=15)
    except error.HTTPError as exc:
        response = exc
    raw = response.read()
    document = json.loads(raw)
    assert document["traceId"]
    print(req.get_method(), path.split("?")[0], response.status, document.get("code","OK"), document["traceId"])
    assert response.status == status, (response.status, status, document.get("code"))
    for value in hidden:
        assert value and value not in str(response.headers) and value not in str(document) and value.encode() not in raw
    if replay is not None:
        assert response.headers["Idempotency-Replayed"] == str(replay).lower()
    if no_store:
        assert "no-store" in response.headers["Cache-Control"]
    if status >= 400:
        assert code and document["code"] == code and not document.get("data")
        assert "Idempotency-Replayed" not in response.headers
        return document
    return document["data"]


def g5(path, who, *args, **kwargs):
    return http(path, who, *args, m=2, **kwargs)


def unchanged(path, who, *args, **kwargs):
    before = business_snapshot()
    result = http(path, who, *args, **kwargs)
    assert before == business_snapshot(), "Committed business facts changed"
    print("CHECK unchanged", before.decode().splitlines()[-1])
    return result


def revoke_action(ops, name, path, body, key, action):
    accounts = g5("admin/accounts?keyword=g1" + name, ops)["items"]
    account, = [a for a in accounts if a["userCode"] == "g1" + name]
    endpoint = "admin/accounts/" + account["id"] + "/roles"
    def replace(version, roles):
        return g5(endpoint, ops, dict(expectedVersion=version, roleIds=roles), method="PUT")
    removed = replace(account["version"], [])
    try:
        assert not removed["roleIds"]
        fresh = login(name)
        assert not g5("auth/me", fresh)["grants"]
        unchanged(path, fresh, body, 403, "FORBIDDEN", key=key)
        print("CHECK original key refused after removal of", action)
    finally:
        restored = replace(removed["version"], account["roleIds"])
        assert set(restored["roleIds"]) == set(account["roleIds"])


def account(ops, roles=None):
    name = "matrix" + uid()[:9].replace("-", "z")
    model, = g5("admin/accounts?keyword=g1student", ops)["items"]
    payload = dict(userCode="g1"+name, displayName=name, departmentId=model["departmentId"],
                   email=name+"@example.test", initialPassword=os.environ["G5_BOOTSTRAP_PASSWORD"],
                   roleIds=model["roleIds"] if roles is None else roles)
    created = g5("admin/accounts", ops, payload, 201)
    assert created["enabled"] and not created["mustChangePassword"]
    return name, login(name)
