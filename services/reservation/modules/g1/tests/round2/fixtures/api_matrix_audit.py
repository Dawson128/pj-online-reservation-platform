"""Probe G6 audit visibility and out-of-order handoff. Dedicated local stack only."""
from api_matrix import (TZ, call, datetime, g5, http, login, os, params, passed, period,
                        setup, timedelta, uid, unchanged)
from api_matrix_scope import scoped
from lab import sql, wait
from uuid import UUID
from urllib import request, error
import json


def g6(path, who, *args, **kwargs):
    os.environ["G1_TEST_M3_PORT"] = os.environ["M3_PORT"]
    return http(path, who, *args, m=3, **kwargs)


def audits(who, **q):
    now = datetime.now(TZ).replace(microsecond=0)
    dates = {"from":(now-timedelta(days=1)).isoformat(), "to":(now+timedelta(days=7)).isoformat()}
    return g6(params("audit-events",dict(dates,**q)),who)


def audit_success(ops, who, row, good):
    room = row["roomId"]
    reviewer = scoped(ops,room,"audit:read")
    trace = wait(lambda: sql(f"""select payload->>'traceId' from m1.g1_outbox
                    where aggregate_id='{UUID(row["id"])}' and payload#>>'{{audit,action}}'='G1-P07'
                    and payload#>>'{{audit,result}}'='SUCCESS' and delivered_at is not null"""),60)
    record, = audits(reviewer, traceId=str(UUID(trace)))["items"]
    assert record == g6("audit-events/"+record["id"],reviewer,
                        hidden=[good, who["Cookie"].split("=")[1], who["X-CSRF-Token"], "password", "roomCode", "payload"])
    assert record["traceId"] == trace and record["action"] == "G1-P07" and record["result"] == "SUCCESS"
    assert record["producer"] == "G1" and record["actorKind"] == "USER" and record["actorId"] == row["ownerId"]
    assert record["roomId"] == room and record["source"] == dict(type="PERSONAL",id=row["id"])
    assert record["before"] == [dict(name="status",value="RESERVED")]
    assert record["after"] == [dict(name="status",value="CHECKED_IN")]
    assert datetime.fromisoformat(record["processedAt"]) >= datetime.fromisoformat(record["effectiveAt"]) == datetime.fromisoformat(row["checkedInAt"])
    passed("AUD-01")


def denied(ops, student, reader):
    unknown = uid()
    rejection = unchanged("reservations/"+unknown+"/check-in",student,dict(expectedVersion="1",roomCode="ABCDEFGH"),
                          404,"NOT_FOUND")
    trace = rejection["traceId"]
    def lookup():
        return audits(ops,traceId=trace)["items"]
    record, = wait(lookup,60)
    assert record["scopeKind"] == "SYSTEM" and record["roomId"] is None
    assert record["result"] == "FAILURE" and record["errorCode"] == "NOT_FOUND"
    assert record["actorId"] == g5("auth/me",student)["userId"] and record["action"] == "G1-P07"
    assert sql(f"""select count(*) from m1.g1_outbox where payload->>'traceId'='{UUID(trace)}'
                   and payload#>>'{{audit,result}}'='SUCCESS'""") == "0"
    assert audits(reader,traceId=trace)["total"] == 0
    g6("audit-events/"+record["id"], reader, status=404, code="NOT_FOUND", hidden=[unknown,trace])
    passed("AUD-02")
    path = "audit-events/"+record["id"]
    assert g6(path,ops) == record
    for method in ("POST","PUT","PATCH","DELETE"):
        req = request.Request("http://127.0.0.1:"+os.environ["M3_PORT"]+"/api/m3/"+path,
                              data=b'{"result":"SUCCESS"}',method=method,
                              headers={**student,"Content-Type":"application/json","Idempotency-Key":uid()})
        try:
            request.urlopen(req,timeout=10)
        except error.HTTPError as exc:
            assert exc.code in (401,403,404,405)
            print("CHECK audit mutation refused",method,exc.code)
        else:
            raise AssertionError("Audit mutation accepted")
        assert g6(path,ops) == record
    passed("AUD-03")


def main():
    setup(__file__)
    ops, student = login("ops"),login("student")
    day = (datetime.now(TZ)+timedelta(days=2)).replace(hour=14,minute=0,second=0,microsecond=0)
    q = period(day)
    seat = next(i["seat"] for i in call(params("seats",dict(q,area="东区")),student)["items"]
                if i["seat"]["code"].startswith("TEST-1-"))
    rid = seat["roomId"]
    reader = scoped(ops,rid,"audit:read","resource:trace","statistics:read")
    denied(ops,student,reader)
    # Hold only this synthetic actor's creation event. The cancellation remains dispatchable.
    actor = UUID(g5("auth/me",student)["userId"])
    sql(f"""create or replace function m1.lab_hold_create() returns trigger language plpgsql as $$
            begin
              if new.payload#>>'{{audit,action}}'='G1-P03' and new.payload->>'actorId'='{actor}' then
                update m1.g1_operation set next_retry_at=now()+interval '1 hour' where operation_id=new.operation_id;
              end if;
              return new;
            end $$;
            create or replace trigger lab_hold_create before insert on m1.g1_outbox
            for each row execute function m1.lab_hold_create();""")
    row = None
    try:
        row = http("reservations",student,dict(q,seatId=seat["id"]),201)
        path = "reservations/"+row["id"]
        cancelled = http(path+"/cancel",student,dict(expectedVersion=row["version"],reason="合成复核"))
        assert cancelled["status"] == "CANCELLED_USER"
        first, = wait(lambda:audits(reader,sourceId=row["id"])["items"],60)
        assert first["action"] == "G1-P06" and first["result"] == "SUCCESS"
        assert sql(f"""select count(*) from m1.g1_outbox where aggregate_id='{UUID(row["id"])}'
                     and aggregate_version=1 and delivered_at is null""") == "1"
    finally:
        sql("drop trigger if exists lab_hold_create on m1.g1_outbox; drop function if exists m1.lab_hold_create()")
        if row:
            sql(f"""update m1.g1_operation set next_retry_at=null where source_id='{UUID(row["id"])}'
                    and status='PENDING'""")
    wait(lambda:sql(f"""select count(*) from m1.g1_outbox where aggregate_id='{UUID(row["id"])}'
                   and delivered_at is not null""")=="2",60)
    events = {i["action"]:i for i in audits(reader,sourceId=row["id"])["items"]}
    assert set(events) == {"G1-P03","G1-P06"} and events["G1-P06"] == first
    assert events["G1-P03"]["after"] == first["before"] == [dict(name="status",value="RESERVED")]
    assert first["after"] == [dict(name="status",value="CANCELLED_USER")]
    assert sql(f"""select string_agg(aggregate_version::text,',' order by delivered_at) from m1.g1_outbox
                   where aggregate_id='{UUID(row["id"])}'""") == "2,1"
    assert http(path,student) == cancelled and cancelled["version"] == "2"
    passed("AUD-04")

    claims = http(params("admin/rooms/"+rid+"/claims",dict(q,seatId=seat["id"],sourceType="PERSONAL")),reader)
    claim, = [i for i in claims["items"] if i["source"] == dict(type="PERSONAL",id=row["id"])]
    assert claim["state"] == "RELEASED" and claim["releasedAt"] and claim["effectiveAt"]
    history = http("admin/claims/"+claim["id"]+"/history",reader)
    assert history["total"] == 2
    for entry in history["items"]:
        assert entry["state"] in ("ACTIVE","RELEASED") and entry["reason"]
        action = "G1-P03" if entry["state"] == "ACTIVE" else "G1-P06"
        record = g6("audit-events/"+entry["auditEventId"],reader)
        assert record == events[action] and record["source"] == claim["source"]
        assert datetime.fromisoformat(entry["effectiveAt"]) == datetime.fromisoformat(record["effectiveAt"])
    assert http(path, reader)["status"] == "CANCELLED_USER"
    passed("AUD-05")


if __name__ == "__main__":
    main()
