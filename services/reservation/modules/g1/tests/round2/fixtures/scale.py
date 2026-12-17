"""Run after scale.sql on an isolated fixture using the loopback-only flow helpers."""
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from threading import Barrier
from flow import call, login, period, params, cancel

def all_pages(path, who, q, rows=False):
    items = []
    for page in (1, 2):
        data = call(params(path, dict(q, page=page, pageSize=100)), who)
        batch = data["rows"] if rows else data
        assert batch["total"] == 103 and batch["page"] == page
        assert len(batch["items"]) == (100 if page == 1 else 3)
        items.extend(batch["items"])
    return items

def main():
    from pathlib import Path
    from hashlib import sha256
    for name in ("flow.py","scale.py","scale.sql"):
        print(name, sha256((Path("infra/test/g1") / name if name.endswith(".sql") else Path(__file__).with_name(name)).read_bytes()).hexdigest())
    admin = login("review")
    students = [login(f"race{i}") for i in range(1, 21)]
    user = students[0]
    day = (datetime.now(timezone(timedelta(hours=8))) + timedelta(days=3)).replace(
        hour=9, minute=0, second=0, microsecond=0)
    dates = dict(startDate=str(day.date()), endDate=str(day.date()))
    directory = all_pages("statistics/rooms", admin, dates)
    ids = [r["roomId"] for r in directory]
    assert len(set(ids)) == 103 and sorted(ids) == ids
    rows = all_pages("statistics", admin, dates, True)
    assert [r["roomId"] for r in rows] == ids
    assert all(r["occupancyRate"] is None and r["reservationCount"] == 0 for r in rows)
    room = next(r for r in directory if r["code"] == "PAGE-1")
    room_id = room["roomId"]
    one = dict(dates, roomId=room_id)
    for endpoint in ("statistics/rooms", "statistics"):
        data = call(params(endpoint, dict(one, pageSize=1, page=2)), admin)
        batch = data.get("rows", data)
        assert batch["total"] == 1 and batch["items"] == []
        wide = dict(one, endDate=str(day.date() + timedelta(days=30)))
        batch = call(params(endpoint, wide), admin)
        assert batch.get("rows", batch)["total"] == (1 if endpoint.endswith("rooms") else 31)
        if endpoint == "statistics":
            last = call(params(endpoint, dict(wide, page=2)), admin)["rows"]
            assert last["items"][-1]["date"] == wide["endDate"]
        call(params(endpoint, dict(one, endDate=str(day.date()+timedelta(days=31)))),
             admin, status=400, code="VALIDATION_ERROR")
    print("PASS 103 rooms, two independent page lists, future counts, 31 and 32 days", flush=True)
    filters = dict(period(day), roomId=room_id, area="南区", seatCode="12")
    def seats(**kwargs):
        return call(params("seats", dict(filters, **kwargs)), user)["items"]
    selected = seats(socketTypes="FIXED,RAIL")
    assert len(selected) == 2 and all(item["available"] for item in selected)
    assert {item["seat"]["socketType"] for item in selected} == {"FIXED", "RAIL"}
    none = seats(socketTypes="NONE")
    assert len(seats()) == 3 and len(none) == 1 and none[0]["seat"]["socketType"] == "NONE"
    seat = selected[0]["seat"]["id"]
    def body(start=day, hours=1):
        return dict(period(start, hours), seatId=seat)
    def history():
        return call(params("reservations", dict(roomId=room_id)), user)["total"]
    before = history()
    rejected = [body(hours=0), body(day+timedelta(minutes=30)), body(hours=1.5),
                body(day-timedelta(days=5)), body(hours=5), body(day+timedelta(days=6))]
    for b in rejected:
        call("reservations", user, b, 422, "TIME_RULE_VIOLATION")
        assert history() == before
    row = call("reservations", user, body(hours=4), 201, replay=False)
    read = call("reservations/" + row["id"], user)
    assert row == read and read["ruleSnapshot"]["maxHours"] == 4
    assert read["status"] == "RESERVED" and datetime.fromisoformat(read["start"]) == day
    assert datetime.fromisoformat(read["end"]) == day + timedelta(hours=4)
    cancel(user, row)
    print("PASS combined sockets and area, six invalid periods and four-hour snapshot", flush=True)
    gate = Barrier(len(students))
    def race(actor):
        gate.wait(timeout=10)
        return call("reservations", actor, body(), (201,409), "RESOURCE_CONFLICT")
    with ThreadPoolExecutor(max_workers=20) as pool:
        results = list(pool.map(race, students))
    assert results.count("RESOURCE_CONFLICT") == 19
    i, winner = next((n,r) for n,r in enumerate(results) if isinstance(r,dict))
    assert winner["status"] == "RESERVED"
    managed = dict(view="MANAGED",roomId=room_id,status="RESERVED",date=str(day.date()))
    def visible():
        return call(params("reservations",managed),admin)
    assert visible()["total"] == 1 and visible()["items"][0]["id"] == winner["id"]
    assert len(seats()) == 2
    cancel(students[i], winner)
    assert visible()["total"] == 0 and len(seats()) == 3
    print("PASS concurrent students=20 created=1 conflicts=19 remaining_after_cancel=0", flush=True)
    cross = call("reservations", user, body(day.replace(hour=23), 2), 201)
    midnight = dict(date=str(day.date()+timedelta(days=1)),roomId=room_id,status="RESERVED")
    assert [r["id"] for r in call(params("reservations",midnight),user)["items"]] == [cross["id"]]
    cancel(user, cross)
    until = call("reservations", user, body(day.replace(hour=23)), 201)
    assert not call(params("reservations",midnight),user)["items"]
    cancel(user, until)
    print("PASS cross-midnight history includes overlap and excludes an exact midnight end")
if __name__ == "__main__":
    main()
