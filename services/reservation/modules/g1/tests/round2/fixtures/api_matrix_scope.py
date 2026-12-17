"""Prepare rooms and minimal roles through G4/G5 public APIs, then verify G1 scope."""
from api_matrix import (TZ, account, call, datetime, g5, http, login, params, passed, period,
                        setup, timedelta, uid, unchanged)
from api_matrix_booking import accepted, cancel, pages, terminal, verify_empty


def role(ops, actions, room=None, department=None):
    scope = dict(kind="ROOM", roomId=room) if room else dict(kind="DEPARTMENT", departmentId=department)
    key = "TEST" + uid().split("-")[0].upper()
    payload = dict(key=key, name=key, grants=[dict(action=a, scope=scope) for a in actions])
    return g5("admin/roles", ops, payload, 201)["id"]


def scoped(ops, room, *actions):
    _, who = account(ops, [role(ops, actions, room)])
    grants = g5("auth/me", who)["grants"]
    assert {i["action"] for i in grants} == set(actions)
    assert all(i["scope"] == dict(kind="ROOM", roomId=room) for i in grants)
    return who


def update_room(admin, rid, values=None, opening=None):
    path = "admin/rooms/" + rid
    version = http(path, admin)["version"]
    change = dict(kind="OPENING_REPLACE", opening=opening) if opening else dict(kind="ROOM_UPDATE", values=values)
    preview = http(path+"/impact-preview", admin, dict(expectedVersion=version, change=change))
    body = dict(expectedVersion=version, impactToken=preview["token"])
    if opening:
        return http(path+"/opening-rules", admin, dict(body, opening=opening), method="PUT")
    return http(path, admin, dict(body, values=values), method="PATCH")["room"]


def make_room(admin, code, area, dept=None, exception=None):
    # scale.sql owns the three socket types. G4-P09 is not registered by this build.
    matched = http(params("admin/rooms",dict(keyword=code)),admin)["items"]
    rid, = [r["id"] for r in matched if r["code"] == code]
    update_room(admin, rid, values=dict(area=area,schoolWide=not dept,deptId=dept))
    weekly = [dict(weekday=d, start="08:00", end="22:00") for d in range(1,8)]
    days = [dict(date=str(exception), intervals=[dict(start="10:00",end="18:00")])] if exception else []
    update_room(admin, rid, opening=dict(weekly=weekly, exceptions=days))
    path = "admin/rooms/" + rid
    rows = http(params("admin/seats",dict(roomId=rid)),admin)["items"]
    seats = {i["socketType"]: i["id"] for i in rows}
    assert set(seats) == {"NONE","RAIL","FIXED"}
    return http(path, admin), seats


def forbidden(path, who, rid, tag, others=()):
    error = unchanged(path, who, status=403, code="FORBIDDEN", hidden=(rid, "total", *others))
    assert not error["details"]["conflicts"]
    passed(tag)


def search(user, day, area, first, second, third):
    r, seats = first
    local, outside = second[0], third[0]
    q = dict(period(day), area=area)
    result = http(params("rooms", q), user, hidden=(outside["id"], outside["name"]))
    assert result["total"] == len(result["items"]) == 2
    assert {i["room"]["id"] for i in result["items"]} == {r["id"], local["id"]}
    for item in result["items"]:
        data = item["room"]
        expected = r if data["id"] == r["id"] else local
        for key in ("name", "location", "opening", "schoolWide", "deptId"):
            assert data[key] == expected[key]
        assert item["availableSeatCount"] == 3 and item["reasons"] == []
    passed("P01-01", "AUTH-01")
    for path, tag in (("rooms","P01-04"), ("seats","P02-20")):
        forbidden(params(path, dict(q, roomId=outside["id"])), user, outside["id"], tag, [outside["name"]])
    before = call("reservations", user)
    unchanged("reservations", user, dict(period(day), seatId=third[1]["FIXED"]),
              403, "FORBIDDEN", hidden=[outside["name"]])
    assert call("reservations", user)["items"] == before["items"]
    passed("P03-11")
    own = dict(q, roomId=r["id"])
    def filtered(**filters):
        result = http(params("seats", dict(own, seatCode="12", **filters)), user)
        assert result["total"] == len(result["items"])
        assert all(i["available"] and i["seat"]["roomId"] == r["id"] for i in result["items"])
        return [i["seat"]["id"] for i in result["items"]]
    assert set(filtered(socketTypes="FIXED,RAIL")) == {seats["FIXED"], seats["RAIL"]}
    assert set(filtered()) == set(seats.values())
    passed("P02-02")
    assert filtered(socketTypes="RAIL,RAIL") == filtered(socketTypes="RAIL") == [seats["RAIL"]]
    passed("P02-04")
    assert filtered(socketTypes="FIXED") == [seats["FIXED"]]
    passed("P02-19")
    pages("rooms", user, own, dict(q, area=uid()), ("P01-11","P01-12"))
    pages("seats", user, dict(own, socketTypes="NONE"), dict(own, seatCode=uid()), ("P02-12","P02-13"))
    for endpoint, prefix, first_id in [("rooms","P01",13), ("seats","P02",14)]:
        for i, delta in enumerate([0,-1,9] if endpoint=="seats" else [0,-1]):
            unchanged(params(endpoint, dict(own, **period(day, delta))), user,
                      status=422, code="TIME_RULE_VIOLATION")
            passed(f"{prefix}-{first_id+i:02}")
    for i, query in enumerate([params("rooms", dict(own,roomId=r["id"].upper())), params("rooms", dict(own,roomId="")),
                               params("rooms", dict(own,start="")), params("rooms", own)+"&start="+q["start"].replace("+","%2B")]):
        unchanged(query, user, status=400, code="VALIDATION_ERROR")
        passed(f"P01-{17+i}")


def stats(ops, admin, manager, day, user, r, r2, seat):
    today = datetime.now(TZ).date()
    window = dict(startDate=str(today), endDate=str(today))
    full = params("statistics", dict(window, roomId=r))
    forbidden(full, ops, r, "AUTH-02")
    stats_role = role(ops, ["statistics:read"], r)
    _, multi = account(ops, [stats_role, role(ops, ["room:display"], r2)])
    result = http(params("statistics", window), multi, hidden=[r2])["rows"]
    assert result["total"] == len(result["items"]) == 1 and result["items"][0]["roomId"] == r
    passed("AUTH-03")
    dept = g5("auth/me", user)["deptId"]
    _, dept_stats = account(ops, [role(ops, ["statistics:read"], department=dept)])
    forbidden(full, dept_stats, r, "AUTH-04")
    _, only = account(ops, [stats_role])
    assert g5("auth/me", only)["grants"] == [dict(action="statistics:read", scope=dict(kind="ROOM",roomId=r))]
    row = accepted(user, dict(period(day),seatId=seat), 4)
    path = "reservations/"+row["id"]
    results = http(params("reservations", dict(roomId=r, view="MANAGED")), only)
    assert row["id"] in {i["id"] for i in results["items"]} and all(i["roomId"] == r for i in results["items"])
    passed("P04-02")
    detail = http(path, only)
    assert all(detail[k] == row[k] for k in ("id", "roomId", "seatId", "ownerId", "status"))
    passed("P05-03")
    outside = scoped(ops, r2, "statistics:read")
    unchanged(path, outside, status=404, code="NOT_FOUND", hidden=(r,row["id"],row["ownerId"]))
    passed("P05-04")
    for endpoint, extra, tag in [
        ("reservations",dict(view="MANAGED"),"P04-10"),
        ("statistics",window,"P15-21"), ("statistics/rooms",window,"P17-13")]:
        forbidden(params(endpoint,dict(extra,roomId=r2)), only, r2, tag)
    last_room = http("admin/rooms", admin, dict(code=uid(), name="统计当日", type="CLASSROOM",
                     location="三号楼", area="日期测试", capacity=10, schoolWide=True, deptId=None),201)
    assert datetime.fromisoformat(last_room["createdAt"]).date() == today
    only = scoped(ops, last_room["id"], "statistics:read")
    before = str(today - timedelta(days=1))
    for endpoint, tag in (("statistics","P15-18"),("statistics/rooms","P17-10")):
        data = http(params(endpoint, dict(startDate=before,endDate=before)), only)
        verify_empty(data["rows"] if endpoint == "statistics" else data)
        passed(tag)
    window["startDate"] = str(today-timedelta(days=30))
    result = http(params("statistics/rooms", window), only)
    assert result["total"] == len(result["items"]) == 1
    assert result["items"][0]["roomId"] == last_room["id"]
    passed("P17-11")
    missing = uid()
    unchanged(params("statistics/rooms", dict(window, roomId=missing)), manager,
              status=404, code="NOT_FOUND", hidden=[missing])
    passed("P17-04")
    return row


def exception_day(user, day, seat):
    for hour, length, tag in [(9,1,"P03-36"), (10,1,"P03-37"), (17,1,"P03-38"), (17,2,"P03-39")]:
        body = dict(period(day.replace(hour=hour),length), seatId=seat)
        if tag in ("P03-37","P03-38"):
            cancel(user, accepted(user, body, 4))
        else:
            before = call("reservations", user)
            unchanged("reservations", user, body, 409, "RESOURCE_CONFLICT")
            assert call("reservations", user)["items"] == before["items"]
        passed(tag)


def main():
    setup(__file__)
    ops, admin, manager = map(login, ("ops","room","review"))
    day = (datetime.now(TZ)+timedelta(days=2)).replace(hour=9,minute=0,second=0,microsecond=0)
    area = "测试区"+uid()[:8]
    dept = g5("auth/me", admin)["deptId"]
    foreign = g5("admin/departments", ops, dict(code=uid()[:8], name=area), 201)["id"]
    first, second, third = make_room(admin,"PAGE-91",area), make_room(admin,"PAGE-92",area,dept), make_room(admin,"PAGE-93",area,foreign)
    _, user = account(ops)
    identity = g5("auth/me", user)
    assert not identity["mustChangePassword"] and identity["deptId"] == dept
    search(user, day, area, first, second, third)
    rid = first[0]["id"]
    row = stats(ops, admin, manager, day, user, rid, second[0]["id"], first[1]["FIXED"])
    code = call("rooms/"+rid+"/display-code", admin)["code"]
    assert not update_room(admin, rid, values=dict(enabled=False))["enabled"]
    cancelled = http("reservations/"+row["id"], user)
    assert cancelled["status"] == "CANCELLED_SYSTEM"
    terminal(user, cancelled, code, ("P06-18", "P07-20"))
    special = make_room(admin, "PAGE-94", area, exception=day.date())
    exception_day(user, day, special[1]["FIXED"])


if __name__ == "__main__":
    main()
