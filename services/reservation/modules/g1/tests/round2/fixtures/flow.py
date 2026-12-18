"""Run only against the dedicated local fixture. Never print cookies, secrets or room codes."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from threading import Barrier
from urllib import request, parse, error
from uuid import uuid4
import os
import json
import re
import subprocess
from hashlib import sha256
from pathlib import Path

if not __debug__ or os.environ.get("G1_REAL_E2E") != "1":
    raise SystemExit("This test needs assertions enabled and G1_REAL_E2E=1")


def uid():
    return str(uuid4())


def business_snapshot():
    assert re.fullmatch(r"g1(?:verify[0-9]+|demo)", os.environ.get("COMPOSE_PROJECT_NAME",""))
    query = Path("infra/test/g1/snapshot.sql").read_bytes()
    output = subprocess.check_output(["docker","compose","exec","-T","postgres","psql","-XqAt",
                                      "-U","postgres","-d","campus"],input=query,timeout=15)
    assert re.fullmatch(rb"1\n[a-f0-9]{32}\n",output)
    return output


def call(path, user=None, body=None, status=200, code=None, key=None, csrf=True, replay=None, hidden=None):
    check = (not csrf or replay is True) and os.environ.get("G1_VERIFY_EFFECTS")=="1"
    if check:
        before = business_snapshot()

    headers = {"Content-Type": "application/json", **(user or {})}
    if not csrf:
        headers.pop("X-CSRF-Token", None)
    if body is not None and key is not False:
        headers["Idempotency-Key"] = key or uid()
    module = "M2" if path == "auth/login" else "M1"
    port = int(os.environ.get(f"G1_TEST_{module}_PORT", "18482" if module == "M2" else "18481"))
    prefix = f"{port}/api/{module.lower()}/"
    req = request.Request("http://127.0.0.1:" + prefix + path, headers=headers,
                          data=None if body is None else json.dumps(body).encode())
    try:
        reply = request.urlopen(req, timeout=10)
    except error.HTTPError as refused:
        reply = refused
    raw = reply.read()
    data = json.loads(raw)
    if hidden:
        assert hidden not in str(reply.headers) and hidden not in str(data) and hidden.encode() not in raw
        print("CHECK hidden display code absent in headers, raw body and decoded fields")
    if check:
        assert before == business_snapshot(), "Unexpected committed side effect"
        action = "create" if path=="reservations" else path.split("/")[-1]
        print("CHECK unchanged", "replay" if replay else "csrf", action,
              sha256(Path("infra/test/g1/snapshot.sql").read_bytes()).hexdigest())
    assert reply.status in (status if isinstance(status, tuple) else (status,)), (
        path.split("?")[0], reply.status, data.get("code"), status)
    if path == "auth/login":
        return {"Cookie": reply.headers["Set-Cookie"].split(";")[0], "X-CSRF-Token": data["data"]["csrfToken"]}
    assert data["traceId"]
    if reply.status >= 400:
        assert not data.get("data")
        assert not code or code == data["code"], (path, data["code"], code)
        return data["code"]
    if "display-code" in path:
        assert "no-store" in reply.headers["Cache-Control"]
    if replay is not None:
        assert reply.headers["Idempotency-Replayed"] == str(replay).lower()
    return data["data"]


def passed(*names):
    for name in names:
        print("PASS", name, flush=True)


def login(user):
    return call("auth/login", body=dict(account="g1" + user, password=os.environ["G5_BOOTSTRAP_PASSWORD"]))


def period(start, hours=1):
    return dict(start=start.isoformat(), end=(start + timedelta(hours=hours)).isoformat())


def invalid(path, who, body=None, **kwargs):
    return call(path, who, body, 400, "VALIDATION_ERROR", **kwargs)


def params(path, q):
    return path + "?" + parse.urlencode(q)


def race(users, bodies, conflict):
    barrier = Barrier(2)

    def attempt(pair):
        barrier.wait(timeout=5)
        return call("reservations", *pair, status=(201, 409), code=conflict)

    with ThreadPoolExecutor(2) as pool:
        results = list(pool.map(attempt, zip(users, bodies)))
    assert results.count(conflict) == 1
    winner = 1 - results.index(conflict)
    row = results[winner]
    assert row["status"] == "RESERVED"
    for user in users:
        rows = call(params("reservations", dict(date=row["start"][:10], status="RESERVED")), user)
        assert rows["total"] == (1 if user == users[winner] else 0)
        if rows["total"]:
            assert rows["items"][0]["id"] == row["id"]
    cancel(users[winner], row)


def cancel(who, row):
    body = dict(expectedVersion=row["version"], reason="结束联调")
    path = "reservations/" + row["id"] + "/cancel"
    key = uid()
    result = call(path, who, body, key=key, replay=False)
    assert result["status"] == "CANCELLED_USER" and result["cancelReason"] == body["reason"]
    assert result == call(path, who, body, key=key, replay=True)
    assert result == call(path[:-7], who)
    return result


def main():
    from hashlib import sha256
    from pathlib import Path
    print("flow.py", sha256(Path(__file__).read_bytes()).hexdigest())
    student, other, admin, room = map(login, ("student", "other", "review", "room"))
    day = (datetime.now(timezone(timedelta(hours=8))) + timedelta(days=2)).replace(
        hour=9, minute=0, second=0, microsecond=0)
    dates = dict(startDate=str(day.date()), endDate=str(day.date()))
    q = period(day)
    rooms = call(params("rooms", q), student)["items"]
    assert len(rooms) == 2
    room_id = rooms[0]["room"]["id"]
    code_path = "rooms/" + room_id + "/display-code"
    codes = call(code_path, room)
    assert re.fullmatch("[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{8}", codes["code"])
    assert codes["roomId"] == room_id and codes["date"] == str(datetime.now(day.tzinfo).date())
    midnight_today = datetime.now(day.tzinfo).replace(hour=0, minute=0, second=0, microsecond=0)
    assert datetime.fromisoformat(codes["validUntil"]) == midnight_today + timedelta(days=1)
    assert datetime.fromisoformat(codes["validFrom"]) == midnight_today
    call(code_path, student, status=404, code="NOT_FOUND", hidden=codes["code"])
    invalid(code_path + "?extra=true", room)
    invalid("reservation-rules?extra=true", student)
    passed("P08-01", "P08-02", "P08-07", "P16-05")
    for path, who, query, prefix, start, dup in [
        ("rooms", student, q, "P01", 8, 15), ("seats", student, q, "P02", 9, 17),
        ("reservations", student, {}, "P04", 5, 11), ("violations", student, {}, "P09", 4, 10),
        ("admin/appeals", admin, {}, "P11", 4, 10), ("statistics", admin, dates, "P15", 14, 22),
        ("statistics/rooms", admin, dates, "P17", 6, 14)
    ]:
        call(params(path, query), who)
        for index, bad in enumerate((dict(extra="true"), dict(page=0), dict(pageSize=101))):
            invalid(params(path, {**query, **bad}), who)
            passed(f"{prefix}-{start + index:02}")
        invalid(params(path, {**query, "page": 1}) + "&page=2", who)
        passed(f"{prefix}-{dup:02}")
    midnight = day.replace(hour=23)
    crossing = period(midnight, 8)
    full = call(params("rooms", crossing), student)
    assert full["total"] == len(full["items"]) == 2
    for item in full["items"]:
        assert datetime.fromisoformat(item["start"]) == midnight
        assert datetime.fromisoformat(item["end"]) == midnight + timedelta(hours=8)
    print("CHECK Shanghai 23:00 to next day 07:00 on every room")
    crossing["end"] = (midnight + timedelta(hours=8, milliseconds=1)).isoformat()
    call(params("rooms", crossing), student, status=422, code="TIME_RULE_VIOLATION")
    invalid(params("seats", dict(**q, socketTypes="FIXED,,NONE")), student)
    call("reservations?view=MANAGED", student, status=403, code="FORBIDDEN")
    call("admin/appeals", student, status=403, code="FORBIDDEN")
    passed("P01-05", "P01-06", "P02-05", "P04-03", "P11-02")
    seats = [call(params("seats", dict(**q, roomId=r["room"]["id"])), student)["items"][0]["seat"] for r in rooms]
    a, b = [dict(**q, seatId=s["id"]) for s in seats]
    race([student, other], [a, a], "RESOURCE_CONFLICT")
    passed("P03-02")
    race([student, student], [a, b], "USER_TIME_CONFLICT")
    passed("P03-03")
    invalid("reservations", student, dict(**a, extra=True))
    invalid("reservations", student, a, key=False)
    call("reservations", student, a, 403, csrf=False)
    assert not call(params("reservations", dict(date=str(day.date()), status="RESERVED")), student)["total"]
    passed("P03-13", "P03-14", "P03-15")
    key = uid()
    row = call("reservations", student, a, 201, key=key, replay=False)
    assert row == call("reservations", student, a, 201, key=key, replay=True)
    call("reservations", student, b, 409, "IDEMPOTENCY_CONFLICT", key=key)
    path = "reservations/" + row["id"]
    assert row == call(path, student) and row["seatId"] == a["seatId"] and row["roomId"] == room_id
    assert row["ruleSnapshot"] and row["status"] == "RESERVED"
    assert datetime.fromisoformat(row["start"]) == day and datetime.fromisoformat(row["end"]) == day + timedelta(hours=1)
    history = call(params("reservations", dict(date=str(day.date()), status="RESERVED")), student)
    assert history["total"] == 1 and history["items"][0]["id"] == row["id"]
    call(path, other, status=404, code="NOT_FOUND")
    invalid(path + "?extra=true", student)
    passed("P03-01", "P03-16", "P03-17", "P05-02", "P05-06")
    for action, fields, prefix, start in [("cancel", dict(reason="测试"), "P06", 5),
                                          ("check-in", dict(roomCode=codes["code"]), "P07", 11)]:
        url = path + "/" + action
        body = dict(expectedVersion=row["version"], **fields)
        invalid(url, student, dict(**body, extra=True))
        invalid(url, student, body, key=False)
        call(url, student, body, 403, csrf=False)
        invalid(url, student, dict(expectedVersion=1, **fields))
        if action == "cancel":
            call(url, other, body, 404, "NOT_FOUND")
            passed("P06-03")
        assert call(path, student) == row
        passed(*(f"{prefix}-{start + i:02}" for i in (0, 1, 2, 7)))
    adjacent = call("reservations", student, dict(seatId=a["seatId"], **period(day + timedelta(hours=1))), 201)
    assert adjacent["id"] != row["id"]
    passed("P03-08")
    cancel(student, adjacent)
    final = cancel(student, row)
    call(path + "/cancel", student, dict(expectedVersion=final["version"], reason="重试"), 409, "STATE_CONFLICT")
    assert call(path, student) == final
    passed("P06-08", "P06-17")
    print("G1 local HTTP scenarios complete")


if __name__ == "__main__":
    main()
