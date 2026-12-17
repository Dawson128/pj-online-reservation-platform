"""Use fresh due.sql violations. May follow api_matrix_sessions.py. Run before advancing the clock."""
from api_matrix import (TZ, account, call, datetime, g5, http, login, params, passed, period,
                        revoke_action, setup, timedelta, uid, unchanged)
from api_matrix_booking import pages, terminal
from api_matrix_scope import forbidden, role, scoped


def concealed(ops, room, action, path, body, hidden, tag):
    who = scoped(ops, room, action)
    error = unchanged(path, who, body, 404, "NOT_FOUND", hidden=hidden)
    assert not error["details"]["conflicts"] and not error["details"]["fields"]
    passed(tag)


def main():
    setup(__file__)
    ops, admin, review, owner, other = map(login, ("ops", "room", "review", "student", "other"))
    rows = call("violations?status=ACTIVE", owner)["items"]
    assert len(rows) == 2
    r = rows[0]["roomId"]
    q = period((datetime.now(TZ)+timedelta(days=2)).replace(hour=9,minute=0,second=0,microsecond=0))
    r2 = next(i["room"]["id"] for i in call(params("rooms",dict(q,area="东区")),owner)["items"]
              if i["room"]["code"] == "TEST-1")
    assert r2 != r
    display = "rooms/"+r+"/display-code"
    code = call(display, admin)["code"]
    no_show = call("reservations/"+rows[0]["reservationId"], owner)
    assert no_show["status"] == "CANCELLED_NO_SHOW"
    terminal(owner, no_show, code, ("P06-19","P07-21"))
    hidden = [r, code, no_show["ownerId"], no_show["roomName"]]
    concealed(ops, r2, "room:display", display, None, hidden, "P08-09")

    existing = next((v for v in rows if v["appealId"]), None)
    if existing:
        pending = call("appeals/"+existing["appealId"], owner)
    else:
        existing = rows[0]
        pending = http("violations/"+existing["id"]+"/appeals",owner,dict(text="需要复核"),201)
    direct = next(v for v in rows if not v["appealId"] and v["id"] != existing["id"])
    appeal_id = pending["id"]
    assert pending["status"] == "PENDING"
    reviewer = scoped(ops, r, "violation:review")
    reader = scoped(ops, r, "violation:read")
    forbidden("violations?view=MANAGED&roomId="+r2, reader, r2, "P09-09")
    forbidden("admin/appeals?roomId="+r2, reviewer, r2, "P11-09")
    one = dict(roomId=r, status="PENDING")
    pages("admin/appeals", reviewer, one, dict(one,status="KEPT"), ("P11-07","P11-08"))

    decision = "admin/appeals/"+appeal_id+"/decision"
    target = dict(expectedVersion=pending["version"], decision="KEEP", reason="记录有效",
                  evidence=[dict(kind="RESERVATION",id=existing["reservationId"])])
    correction = "admin/violations/"+direct["id"]+"/correct"
    amend = dict(expectedVersion=direct["version"], reason="核"*1000,
                 evidence=[dict(kind="RESERVATION",id=direct["reservationId"])])
    concealed(ops, r2, "violation:review", decision, target, hidden+[appeal_id,pending["text"]], "P13-25")
    concealed(ops, r2, "violation:correct", correction, amend, hidden+[direct["id"]], "P14-24")

    _, split = account(ops,[role(ops,["violation:read"],r),role(ops,["violation:correct"],r2)])
    assert direct["id"] in [x["id"] for x in http("violations?view=MANAGED",split)["items"]]
    denial = unchanged(correction,split,amend,403,"FORBIDDEN")
    from api_matrix_audit import audits, g6
    from lab import wait
    trace = denial["traceId"]
    inspector, outsider = [scoped(ops,room,"audit:read") for room in (r,r2)]
    record, = wait(lambda:audits(inspector,traceId=trace)["items"],60)
    assert record["scopeKind"]=="ROOM" and record["roomId"]==r
    assert record["action"]=="G1-P14" and record["errorCode"]=="FORBIDDEN" and record["result"]=="FAILURE"
    assert record["source"]["id"]==direct["id"] and record["actorId"]==g5("auth/me",split)["userId"]
    assert audits(outsider,traceId=trace)["total"]==0
    g6("audit-events/"+record["id"],outsider,status=404,code="NOT_FOUND",hidden=[trace,direct["id"]])
    print("CHECK scoped P14 denial visible only in target room",trace)
    print("CHECK readable violation, correction scope in the other room only")
    appeal_key = uid()
    violation = next(v for v in call("violations?status=ACTIVE",other)["items"] if not v["appealId"])
    path = "violations/"+violation["id"]+"/appeals"
    text = dict(text="维护记录复核")
    new = http(path, other, text, 201, key=appeal_key, replay=False)
    assert new["status"] == "PENDING" and new["violation"]["id"] == violation["id"]
    revoke_action(ops,"other",path,text,appeal_key,"violation:appeal")
    passed("P10-13")

    decision_key = uid()
    kept = http(decision, review, target, key=decision_key, replay=False)
    assert kept["status"] == "KEPT" and kept["version"] != pending["version"]
    revoke_action(ops, "review", decision, target, decision_key, "violation:review")
    passed("P13-11")
    listed = http(params("admin/appeals", one), reviewer)
    assert listed["total"] == 1 and listed["items"][0]["id"] == new["id"]
    assert listed["items"][0]["status"] == "PENDING" and listed["items"][0]["violation"]["roomId"] == r
    passed("P11-01")

    review = login("review")
    correction_key = uid()
    corrected = http(correction, review, amend, key=correction_key,replay=False)
    assert corrected["status"] == "CORRECTED" and corrected["correction"]["reason"] == amend["reason"]
    assert corrected["version"] != direct["version"] and not corrected["appealId"]
    assert call("violations?status=CORRECTED", owner)["items"] == [corrected]
    passed("P14-15")
    revoke_action(ops, "review", correction, amend, correction_key, "violation:correct")
    passed("P14-10")
    unchanged("violations/"+direct["id"]+"/appeals", owner, text, 409, "STATE_CONFLICT")
    assert call("violations?status=CORRECTED", owner)["items"] == [corrected]
    passed("P10-03")

    pages("violations", owner, dict(view="OWN",roomId=r,status="ACTIVE"),
          dict(view="OWN",roomId=r2), ("P09-07","P09-08"))
    managed = http("violations?view=MANAGED", reader)
    assert managed["total"] == len(managed["items"]) == 5
    assert all(item["roomId"] == r for item in managed["items"])
    assert corrected in managed["items"] and corrected["correction"]["evidence"] == amend["evidence"]
    passed("P09-02")


if __name__ == "__main__":
    main()
