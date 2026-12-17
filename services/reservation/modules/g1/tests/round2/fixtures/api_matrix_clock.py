"""Run last, on a disposable g1verify stack with clock_lab.py available.
Do not reuse the stack. Advances the test DB clock and disables one fixture room.
"""
from api_matrix import (TZ, account, call, datetime, g5, http, login, params, passed, period,
                        setup, timedelta, uid, unchanged)
from api_matrix_booking import accepted, invalid_create, terminal, verify_empty
from api_matrix_scope import update_room
from clock_lab import at, clock, sql, wait
from api_matrix_checkin import main as checkin
from api_matrix_audit import audit_success


def freeze(when):
    at(when)
    assert sql(f"select m1.clock_timestamp() = '{when.isoformat()}'::timestamptz") == "t"


def main():
    setup(__file__)
    clock()
    day = (datetime.now(TZ)+timedelta(days=4)).replace(hour=8, minute=0, second=0, microsecond=0)
    freeze(day)
    start = day+timedelta(hours=1)
    ops, admin = login("ops"), login("room")
    owner_name, owner = account(ops)
    _, other = account(ops)
    q = dict(period(start), area="东区")
    rooms = {item["room"]["code"]:item["room"]["id"] for item in call(params("rooms", q), owner)["items"]}
    rid = rooms["TEST-1"]
    good, wrong = [call("rooms/"+rooms[room]+"/display-code",admin)["code"] for room in ("TEST-1","TEST-2")]
    assert good != wrong
    seats = [s["seat"]["id"] for s in call(params("seats",dict(q,roomId=rid)), owner)["items"]]
    assert len(seats) >= 4
    wait(lambda:sql("select count(*) from m1.reservation where status in ('RESERVED','CHECKED_IN') and end_at<=m1.clock_timestamp()")=="0")
    # Allow the scheduled rotation and settlement jobs two scan intervals after a date jump.
    import time
    time.sleep(21)
    invalid_create(owner, dict(period(day), seatId=seats[0]), "start", "P03-26")
    missed = accepted(owner, dict(period(start), seatId=seats[0]), 4)
    path = "reservations/"+missed["id"]
    command = dict(expectedVersion=missed["version"], roomCode=good)
    freeze(start-timedelta(minutes=15,milliseconds=1))
    unchanged(path+"/check-in", owner, command, 422, "CHECKIN_WINDOW_CLOSED")
    assert call(path, owner) == missed
    passed("P07-24")
    freeze(day.replace(minute=46))
    for invalid in ("ABCDEF😀", "ABCDEFGH😀"):
        failure = unchanged(path+"/check-in", owner, dict(command, roomCode=invalid), 400, "VALIDATION_ERROR")
        assert any(f["field"]=="roomCode" and "8" in f["reason"] for f in failure["details"]["fields"])
    print("CHECK P07 roomCode field length 7 and 9")
    assert sql(f"select count(*) from m1.g1_code_failure where owner_id='{missed['ownerId']}' and failed_at=m1.clock_timestamp()")=="0"
    http(path+"/check-in", owner, dict(command, roomCode="ABCDEFG😀"), 422, "CODE_INVALID")
    print("CHECK P07 code points 7 invalid, 8 wrong")
    for _ in range(4):
        http(path+"/check-in", owner, dict(command, roomCode=wrong), 422, "CODE_INVALID")
    assert sql(f"select count(*) from m1.g1_code_failure where owner_id='{missed['ownerId']}' and failed_at=m1.clock_timestamp()") == "5"
    wait(lambda:sql(f"select count(*) from m1.g1_reminder where reservation_id='{missed['id']}' and kind='EARLY'")=="1")
    freeze(day.replace(minute=50))
    checkin(day.replace(minute=50))
    freeze(day.replace(minute=50,second=59,microsecond=999000))
    err = unchanged(path+"/check-in", owner, command, 429, "RATE_LIMITED")
    assert err["details"]["retryAfterSeconds"] == 1
    current = call(path, owner)
    assert current["status"] == "RESERVED" and not current["checkedInAt"] and current["version"] == missed["version"]
    passed("P07-30")
    freeze(start)
    unchanged(path+"/cancel", owner, dict(expectedVersion=missed["version"], reason="开始后取消"),409,"STATE_CONFLICT")
    current = call(path, owner)
    assert current["status"] == "RESERVED" and current["version"] == missed["version"] and not current["cancelledAt"]
    passed("P06-02")

    later = day.replace(hour=11)
    checked = accepted(owner, dict(period(later), seatId=seats[0]), 4)
    checked_path = "reservations/"+checked["id"]
    freeze(later-timedelta(minutes=10))
    result = http(checked_path+"/check-in",owner,dict(expectedVersion=checked["version"],roomCode=good))
    assert result["status"] == "CHECKED_IN"
    audit_success(ops, owner, result, good)
    freeze(later+timedelta(hours=1))
    wait(lambda:sql("select count(*) from m1.reservation where status in ('CHECKED_IN','RESERVED') and end_at<=m1.clock_timestamp()")=="0")
    completed = http(checked_path, owner)
    assert completed["status"] == "COMPLETED" and completed["checkedInAt"] == result["checkedInAt"]
    terminal(owner, completed, good, ("P06-20","P07-22"))
    earlier = http(path,owner)
    assert earlier["status"] == "CANCELLED_NO_SHOW" and earlier["violationId"] and earlier["cancelledAt"]
    late = day.replace(hour=23)
    delayed = accepted(owner,dict(period(late),seatId=seats[0]),4)
    foreign = accepted(other,dict(period(late),seatId=seats[1]),4)
    next_day = (day+timedelta(days=1)).replace(hour=0, minute=3)
    freeze(next_day)
    wait(lambda:sql(f"select count(*) from m1.violation where reservation_id in ('{delayed['id']}','{foreign['id']}')")=="2")
    dates = dict(view="OWN",status="ACTIVE",date=str(day.date()))
    items = http(params("violations", dates), owner)
    assert items["total"] == 2 and {i["reservationId"] for i in items["items"]} == {missed["id"],delayed["id"]}
    assert all(i["ownerId"] == missed["ownerId"] and i["status"] == "ACTIVE" for i in items["items"])
    last = next(i for i in items["items"] if i["reservationId"] == delayed["id"])
    assert datetime.fromisoformat(last["occurredAt"]) == late+timedelta(minutes=15)
    assert datetime.fromisoformat(last["processedAt"]) == next_day
    verify_empty(http(params("violations", dict(dates,date=str(next_day.date()))), owner))
    passed("P09-01")

    identity = g5("auth/me", owner)
    dept = g5("admin/departments",ops,dict(code=uid()[:8],name="调院"+uid()[:8]),201)
    changed = g5("admin/accounts/"+identity["userId"],ops,
                 dict(expectedVersion=identity["accountVersion"],departmentId=dept["id"]), method="PATCH")
    assert changed["departmentId"] == dept["id"] != identity["deptId"]
    # Align G4 preview and commit with the real G5 qualification clock after settlement.
    at(datetime.now(TZ), True)
    assert not update_room(admin,rid,values=dict(enabled=False))["enabled"]
    fresh = login(owner_name)
    assert g5("auth/me",fresh)["deptId"] == dept["id"]
    for saved in (completed,earlier):
        current = http("reservations/"+saved["id"],fresh,hidden=(good,wrong))
        assert current == saved
    passed("P05-01")


if __name__ == "__main__":
    main()
