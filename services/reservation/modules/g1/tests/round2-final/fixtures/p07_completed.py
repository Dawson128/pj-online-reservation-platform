"""TC-P07-22-api. Dedicated g1verify stack, demo + due seed, round2/fixtures on PYTHONPATH."""
from api_matrix import (TZ, account, call, datetime, http, login, params, passed,
                        period, setup, timedelta, uid, unchanged)
from api_matrix_booking import accepted
from clock_lab import at, clock, sql, wait


def main():
    setup(__file__)
    clock()
    start = (datetime.now(TZ) + timedelta(days=3)).replace(hour=11, minute=0, second=0, microsecond=0)
    at(start - timedelta(hours=2))
    _, owner = account(login("ops"))
    _, other = account(login("ops"))
    query = dict(period(start), area="东区")
    room, = [r["room"] for r in call(params("rooms", query), owner)["items"]
             if r["room"]["code"] == "TEST-1"]
    seat = call(params("seats", dict(query, roomId=room["id"])), owner)["items"][0]["seat"]
    row = accepted(owner, dict(period(start), seatId=seat["id"]), 4)
    detail = "reservations/" + row["id"]
    path = detail + "/check-in"
    at(start)
    code = call("rooms/" + room["id"] + "/display-code", login("room"))["code"]
    initial_key, new_key = uid(), uid()
    assert initial_key != new_key
    first = http(path, owner, dict(expectedVersion=row["version"], roomCode=code),
                 key=initial_key, replay=False)
    assert first["status"] == "CHECKED_IN" and first["checkedInAt"]
    at(start + timedelta(hours=1))
    wait(lambda: sql(f"select status from m1.reservation where id='{row['id']}'") == "COMPLETED")
    done = http(detail, owner)
    assert done["id"] == first["id"] == row["id"] and done["status"] == "COMPLETED"
    assert done["checkedInAt"] == first["checkedInAt"]
    body = dict(expectedVersion=done["version"], roomCode=code)
    repeat = unchanged(path, owner, body, status=200, key=new_key, replay=False)
    assert repeat == done == http(detail, owner)
    print("CHECK P07-22 fresh key HTTP 200 COMPLETED original checkedInAt and version unchanged")
    assert unchanged(path, owner, body, key=new_key, replay=True) == done
    unchanged(path, other, body, 404, "NOT_FOUND")
    unchanged(detail + "/cancel", owner, dict(expectedVersion=done["version"], reason="终态对照"),
              409, "STATE_CONFLICT")
    assert http(detail, owner) == done
    print("CHECK P07-22 replay 200 other 404 completed cancel 409 no business changes")
    passed("P07-22")


if __name__ == "__main__":
    main()
