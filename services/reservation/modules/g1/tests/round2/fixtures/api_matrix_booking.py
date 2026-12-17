"""Exercise rules, duration boundaries, history, privacy and idempotency on a dedicated stack."""
from api_matrix import (TZ, account, call, datetime, g5, http, login, params, passed, period,
                        revoke_action, setup, timedelta, uid, unchanged)


def verify_empty(data, past_end=False):
    assert data["items"] == [] and data["page"] == (2 if past_end else 1)
    assert data["pageSize"] == (1 if past_end else 20) and data["total"] == (1 if past_end else 0)


def pages(path, who, one, empty, tags):
    first = http(params(path, one), who)
    assert first["total"] == len(first["items"]) == 1
    verify_empty(http(params(path, dict(one, page=2, pageSize=1)), who), True)
    passed(tags[0])
    verify_empty(http(params(path, empty), who))
    passed(tags[1])


def cancel(who, row, count=1, key=None):
    path = "reservations/" + row["id"]
    body = dict(reason="因"*count, expectedVersion=row["version"])
    result = http(path+"/cancel", who, body, key=key, replay=False)
    assert result["status"] == "CANCELLED_USER" and result["cancelReason"] == body["reason"]
    assert result["cancelledAt"] and call(path, who) == result
    return result


def terminal(who, row, code, tags):
    path = "reservations/" + row["id"]
    for action, fields, tag in (("cancel", dict(reason="课程调整"), tags[0]),
                                ("check-in", dict(roomCode=code), tags[1])):
        if tag:
            unchanged(path+"/"+action, who, dict(fields, expectedVersion=row["version"]), 409, "STATE_CONFLICT")
            assert call(path, who) == row
            passed(tag)


def invalid_create(who, body, field, tag, hidden=(), status=422, code="TIME_RULE_VIOLATION"):
    before = call("reservations", who)
    error = unchanged("reservations", who, body, status, code, hidden=hidden)
    if field:
        assert any(f["field"] == field and f["reason"] for f in error["details"]["fields"])
    after = call("reservations", who)
    assert after["total"] == before["total"] and after["items"] == before["items"]
    passed(tag)


def accepted(who, body, limit, key=None):
    row = http("reservations", who, body, 201, key=key, replay=False)
    assert row["status"] == "RESERVED" and row["seatId"] == body["seatId"]
    assert row["ruleSnapshot"]["maxHours"] == limit
    for field in ("start", "end"):
        assert datetime.fromisoformat(row[field]) == datetime.fromisoformat(body[field])
    assert call("reservations/" + row["id"], who) == row
    return row


def rules(ops, student, day, seat, other):
    _, blank = account(ops, [])
    assert not g5("auth/me", blank)["grants"]
    config = g5("admin/config", ops)
    assert config["values"]["reservationMaxHours"] == 4
    view = unchanged("reservation-rules", blank, no_store=True)
    assert set(view) == {"configVersion", "effectiveAt", "asOf", "rules"}
    assert view["configVersion"] == config["version"]
    assert datetime.fromisoformat(view["asOf"]) >= datetime.fromisoformat(view["effectiveAt"]) == datetime.fromisoformat(config["effectiveAt"])
    assert view["rules"] == dict(maxHours=4, advanceDays=7, earlyMinutes=15, lateMinutes=15)
    if view["configVersion"] == "1":
        passed("P16-01")
    else:
        print("PARTIAL P16-01 config already advanced")
    body = dict(period(day), seatId=seat)
    invalid_create(student, dict(body, seatId=None), "seatId", "P03-42", [other["userId"], other["displayName"]],
                   400, "VALIDATION_ERROR")
    half = timedelta(minutes=30)
    for tag, overrides, field in [("P03-23", dict(end=body["start"]), "end"),
                                  ("P03-24", dict(start=(day+half).isoformat()), "start"),
                                  ("P03-25", dict(end=(day+3*half).isoformat()), "end"),
                                  ("P03-27", period(day-timedelta(days=3)), "start"),
                                  ("P03-29", period(day, 5), "end")]:
        invalid_create(student, dict(body, **overrides), field, tag)

    def set_limit(hours):
        cfg = g5("admin/config", ops)
        result = g5("admin/config", ops, dict(expectedVersion=cfg["version"],
                    values=dict(config["values"], reservationMaxHours=hours)), method="PATCH")
        assert result["values"]["reservationMaxHours"] == hours
        assert call("reservation-rules", student)["rules"]["maxHours"] == hours

    try:
        assert call("reservation-rules", student)["rules"]["maxHours"] == 4
        requested = dict(body, **period(day, 4))
        set_limit(3)
        invalid_create(student, requested, "end", "P03-10")
        for limit, ok_tag, bad_tag in [(8, "P03-30", "P03-31"), (1, "P03-32", "P03-33")]:
            set_limit(limit)
            row = accepted(student, dict(body, **period(day, limit)), limit)
            passed(ok_tag)
            cancel(student, row)
            invalid_create(student, dict(body, **period(day, limit+1)), "end", bad_tag)
    finally:
        set_limit(4)


def privacy_and_cancel(ops, day, room, seat, spare, display):
    name, who = account(ops)
    _, other = account(ops)
    mine, theirs = (g5("auth/me", user) for user in (who, other))
    body = dict(period(day), seatId=seat)
    key = uid()
    row = accepted(who, body, 4, key)
    second = accepted(other, dict(body, seatId=spare), 4)
    path = "reservations/" + row["id"]
    q = dict(period(day), roomId=room)
    hidden = [display, theirs["userId"], theirs["displayName"], second["id"]]
    for endpoint, tag in [(params("rooms", q), "P01-16"), (params("seats", q), "P02-18"), (path, "P05-07")]:
        result = http(endpoint, who, hidden=hidden)
        if endpoint == path:
            assert result == row
        else:
            assert result["items"]
        passed(tag)
    cancel(other, second)
    conflict = unchanged("reservations", other, body, 409, "RESOURCE_CONFLICT",
                         hidden=[mine["userId"], mine["displayName"], row["id"], "sourceId", "purpose"])
    item, = conflict["details"]["conflicts"]
    assert item["category"] == "PERSONAL_OCCUPIED" and item["roomId"] == room and item["seatId"] == seat
    for part in ("start", "end"):
        assert datetime.fromisoformat(item[part]) == datetime.fromisoformat(body[part])
    passed("P03-43")
    revoke_action(ops, name, "reservations", body, key, "reservation:create")
    passed("P03-18")
    who = login(name)
    assert call(path, who) == row
    for length, tag in [(0, "P06-13"), (1001, "P06-16")]:
        unchanged(path+"/cancel", who, dict(expectedVersion=row["version"], reason="因"*length), 400, "VALIDATION_ERROR")
        passed(tag)
    cancel_key = uid()
    final = cancel(who, row, 1, cancel_key)
    passed("P06-14")
    cancel_body = dict(expectedVersion=row["version"], reason="因")
    unchanged(path+"/cancel", who, dict(cancel_body, reason="另一原因"), 409, "IDEMPOTENCY_CONFLICT", cancel_key)
    passed("P06-09")
    for action, command, tag in [("cancel", cancel_body, "P06-11"),
                                 ("check-in", dict(expectedVersion=row["version"], roomCode=display), "P07-17")]:
        unchanged(path+"/"+action, who, command, 409, "VERSION_CONFLICT")
        assert call(path, who) == final
        passed(tag)
    terminal(who, final, display, (None, "P07-19"))
    revoke_action(ops, name, path+"/cancel", cancel_body, cancel_key, "reservation:cancel")
    passed("P06-10")
    who = login(name)
    cancel(who, accepted(who, body, 4), 1000)
    passed("P06-15")


def history(ops, day, room, seat, spare):
    _, who = account(ops)
    _, other = account(ops)
    midnight = day.replace(hour=0) + timedelta(days=1)
    query = dict(view="OWN", date=str(midnight.date()), roomId=room, status="RESERVED")
    prior = midnight - timedelta(hours=1)
    ending = accepted(who, dict(period(prior), seatId=seat), 4)
    foreign = accepted(other, dict(period(midnight), seatId=spare), 4)
    verify_empty(http(params("reservations", query), who))
    # Same owner cannot hold overlapping bookings. Replace the first one with a longer slot.
    cancel(who, ending)
    crossing = accepted(who, dict(period(prior, 2), seatId=seat), 4)
    result = http(params("reservations", query), who)
    assert result["total"] == 1 and result["items"] == [crossing]
    passed("P04-01")
    next_query = dict(query, date=str((midnight+timedelta(days=1)).date()))
    pages("reservations", who, query, next_query, ("P04-08", "P04-09"))
    cancel(who, crossing)
    cancel(other, foreign)


def main():
    setup(__file__)
    ops, room, student, other = map(login, ("ops", "room", "student", "other"))
    day = (datetime.now(TZ)+timedelta(days=2)).replace(hour=9, minute=0, second=0, microsecond=0)
    seats = call(params("seats", dict(period(day), pageSize=100)), student)["items"]
    seat, spare = [s["seat"] for s in seats if s["seat"]["code"].startswith("TEST-1-")][:2]
    rid = seat["roomId"]
    display = call("rooms/"+rid+"/display-code", room)["code"]
    rules(ops, student, day, seat["id"], g5("auth/me", other))
    privacy_and_cancel(ops, day, rid, seat["id"], spare["id"], display)
    history(ops, day, rid, seat["id"], spare["id"])


if __name__ == "__main__":
    main()
