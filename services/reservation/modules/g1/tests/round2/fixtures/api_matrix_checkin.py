"""Run at :45–:58 against an otherwise idle dedicated demo stack."""
from api_matrix import (TZ, account, call, datetime, http, login, params, passed, period,
                        revoke_action, setup, timedelta, uid, unchanged)


def main(fixed=None):
    setup(__file__)
    now = fixed or datetime.now(TZ)
    assert 45 <= now.minute <= 58 and now.hour < 23
    start = (now + timedelta(hours=1)).replace(minute=0, second=0, microsecond=0)
    room, ops, other = map(login, ("room", "ops", "other"))
    name, student = account(ops)
    q = dict(period(start), area="东区")
    rooms = {i["room"]["code"]: i["room"]["id"] for i in call(params("rooms", q), student)["items"]}
    a, b = [rooms["TEST-" + i] for i in ("1", "2")]
    good, wrong = [call("rooms/" + r + "/display-code", room)["code"] for r in (a, b)]
    assert good != wrong
    seat = call(params("seats", dict(q, roomId=a)), student)["items"][0]["seat"]
    row = http("reservations", student, dict(period(start), seatId=seat["id"]), 201)
    detail = "reservations/" + row["id"]
    path = detail + "/check-in"
    body = dict(expectedVersion=row["version"], roomCode=good)
    for code, tag in [(good[:-1], "P07-26"), (good+"X", "P07-27")]:
        unchanged(path, student, dict(body, roomCode=code), 400, "VALIDATION_ERROR")
        passed(tag)
    unchanged(path, other, body, 404, "NOT_FOUND")
    passed("P07-23")
    http(path, student, dict(body, roomCode=wrong), 422, "CODE_INVALID", hidden=(good, wrong))
    assert call(detail, student) == row
    passed("P07-25")
    key = uid()
    checked = http(path, student, body, key=key, replay=False)
    assert checked["status"] == "CHECKED_IN" and checked["id"] == row["id"]
    assert start - timedelta(minutes=15) <= datetime.fromisoformat(checked["checkedInAt"]) < start
    assert unchanged(path, student, body, key=key, replay=True) == checked == call(detail, student)
    passed("P07-14")
    unchanged(path, student, dict(body, expectedVersion=checked["version"]), 409, "IDEMPOTENCY_CONFLICT", key)
    passed("P07-15")
    assert http(path, student, dict(body, expectedVersion=checked["version"])) == checked == call(detail, student)
    passed("P07-04")
    assert (fixed or datetime.now(TZ)) < start
    unchanged(detail + "/cancel", student, dict(expectedVersion=checked["version"], reason="签到后取消"),
              409, "STATE_CONFLICT")
    assert call(detail, student) == checked
    passed("P06-21")
    revoke_action(ops, name, path, body, key, "reservation:checkin")
    passed("P07-16")


if __name__ == "__main__":
    main()
