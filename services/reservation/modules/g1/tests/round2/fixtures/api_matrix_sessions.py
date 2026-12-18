"""Verify revocation of real G5 sessions on every G1 endpoint. Requires due.sql."""
from api_matrix import (TZ, account, call, datetime, g5, http, login, os, params, passed, period,
                        setup, timedelta, uid, unchanged)


def refused(who, path, hidden, body=None):
    err = unchanged(path, who, body, 401, "UNAUTHENTICATED", hidden=hidden)
    assert set(err) == {"code", "message", "traceId", "details"}
    assert err["details"] == dict(fields=[], conflicts=[], currentVersion=None,
                                 operationId=None, retryAfterSeconds=None)


def main():
    setup(__file__)
    ops, owner, review, room = map(login, ("ops", "student", "review", "room"))
    day = (datetime.now(TZ) + timedelta(days=2)).replace(hour=9, minute=0, second=0, microsecond=0)
    q = period(day)
    dates = dict(startDate=str(day.date()), endDate=str(day.date()))
    user_id = g5("auth/me", owner)["userId"]
    rows = call("violations?status=ACTIVE", owner)["items"]
    a = next((r for r in rows if r["appealId"]), None)
    if a:
        appeal = call("appeals/" + a["appealId"], owner)
    else:
        a = rows[0]
        appeal = http("violations/" + a["id"] + "/appeals", owner, dict(text="会话复核"), 201)
    assert appeal["status"] == "PENDING"
    v = next(r for r in rows if not r["appealId"] and r["id"] != a["id"])
    seat, spare = [i["seat"] for i in call(params("seats", q), owner)["items"][:2]]
    row = http("reservations", owner, dict(q, seatId=seat["id"]), 201)
    res = "reservations/" + row["id"]
    detail = "appeals/" + appeal["id"]
    display = "rooms/" + row["roomId"] + "/display-code"
    code = call(display, room)["code"]
    hidden = [code, user_id, row["id"], row["roomId"], row["roomName"], seat["id"],
              appeal["id"], appeal["text"], a["id"], v["id"]]
    reads = [
        ("P01-07", owner, params("rooms", q)), ("P02-08", owner, params("seats", q)),
        ("P04-04", owner, "reservations?view=OWN"), ("P05-05", owner, res),
        ("P08-06", room, display), ("P09-03", owner, "violations?view=OWN"),
        ("P11-03", review, "admin/appeals?status=PENDING"), ("P12-03", owner, detail),
        ("P15-13", review, params("statistics", dates)), ("P16-04", owner, "reservation-rules"),
        ("P17-05", review, params("statistics/rooms", dates))
    ]
    for _, who, path in reads:
        assert http(path, who)
    writes = [
        ("P03-12", owner, "reservations", dict(period(day+timedelta(hours=1)), seatId=spare["id"])),
        ("P06-04", owner, res+"/cancel", dict(expectedVersion=row["version"], reason="课程调整")),
        ("P07-10", owner, res+"/check-in", dict(expectedVersion=row["version"], roomCode=code)),
        ("P10-07", owner, "violations/"+v["id"]+"/appeals", dict(text="申请复核")),
        ("P13-05", review, "admin/"+detail+"/decision",
         dict(expectedVersion=appeal["version"], decision="KEEP", reason="记录有效",
              evidence=[dict(kind="RESERVATION", id=a["reservationId"])])),
        ("P14-04", review, "admin/violations/"+v["id"]+"/correct",
         dict(expectedVersion=v["version"], reason="记录需冲正",
              evidence=[dict(kind="RESERVATION", id=v["reservationId"])]))
    ]
    for who in (owner, review, room):
        assert g5("auth/logout", who, {}) == {"revoked": True}
    for tag, who, path in reads:
        refused(who, path, hidden)
        passed(tag)
        if tag == "P01-07":
            passed("AUTH-09")
    for tag, who, path, body in writes:
        refused(who, path, hidden, body)
        passed(tag)
    owner = login("student")
    assert call(res, owner) == row and call(detail, owner) == appeal
    http(res+"/cancel", owner, writes[1][3])
    for tag in ("AUTH-10", "AUTH-11"):
        _, signed = account(ops)
        identity = g5("auth/me", signed)
        assert http(params("rooms", q), signed)["items"]
        if tag == "AUTH-10":
            changed = g5("auth/change-password", signed, dict(currentPassword=os.environ["G5_BOOTSTRAP_PASSWORD"],
                         newPassword="Ab2!" + uid()[:15], expectedVersion=identity["accountVersion"]))
            assert changed == dict(passwordChanged=True, reloginRequired=True)
        else:
            disabled = g5("admin/accounts/"+identity["userId"], ops, dict(enabled=False,
                          expectedVersion=identity["accountVersion"]), method="PATCH")
            assert not disabled["enabled"]
        refused(signed, params("rooms", q), hidden)
        passed(tag)


if __name__ == "__main__":
    main()
