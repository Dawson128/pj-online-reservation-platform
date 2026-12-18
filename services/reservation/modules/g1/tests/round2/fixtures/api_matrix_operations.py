"""Disposable stack only. L04/L05 synthetic operation states, real G1/G4 projections and retries."""
from api_matrix import (TZ, account, call, datetime, g5, http, login, params, passed, period,
                        setup, timedelta, uid)
from api_matrix_scope import role, scoped
from lab import sql, wait
from mail_full_faults import trigger
from hashlib import sha256
from uuid import UUID
import json
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor


def synthetic(room, actor, status, count=1, group="G1", since="now()"):
    assert group in ("G1","G4") and status in ("BLOCKED","RETRY_WAIT","RUNNING","SUCCEEDED")
    assert since in ("now()", "date_trunc('second',now())-interval '1 day'")
    result = sql(f"""with fixture as (
       select gen_random_uuid() id,gen_random_uuid() source_id from generate_series(1,{int(count)})
    ) insert into m1.{group.lower()}_operation(id,operation_id,version,owner_group,source_type,source_id,
       room_id,scope_kind,category,actor_id,status,phase,request_digest,accepted_at,needs_attention,
       status_url,created_at,updated_at,next_retry_at)
       select id,id,1,'{group}','PERSONAL',source_id,'{UUID(room)}','ROOM','RESOURCE','{UUID(actor)}',
       '{status}','NONE',repeat('0',64),{since},'{status}'='BLOCKED',
       '/api/m1/operations/'||id,{since},{since},now()+interval '30 days' from fixture returning id""")
    ids = [str(UUID(i)) for i in result.splitlines()]
    assert len(ids) == count
    return ids


def reduce_scope(ops, name, remaining, action, room):
    old = g5("admin/accounts?keyword=g1"+name, ops)["items"][0]
    g5("admin/accounts/"+old["id"]+"/roles",ops,dict(expectedVersion=old["version"],roleIds=[remaining]),method="PUT")
    who = login(name)
    assert g5("auth/me",who)["grants"] == [dict(action=action, scope=dict(kind="ROOM", roomId=room))]
    return who


def two_rooms(ops, rooms, action):
    roles = [role(ops,[action],r) for r in rooms]
    name, who = account(ops,roles)
    assert {a["scope"]["roomId"] for a in g5("auth/me",who)["grants"]} == set(rooms)
    return who, lambda: reduce_scope(ops,name,roles[1],action,rooms[1])


def retry_cancellation(owner, operator, room, day, cmd):
    q = period(day)
    seat = next(i["seat"] for i in call(params("seats",dict(q,area="东区")),owner)["items"]
                if i["seat"]["roomId"] == room)
    booking = http("reservations",owner,dict(q,seatId=seat["id"]),201)
    rid = UUID(booking["id"])
    path = "reservations/"+str(rid)
    reason = "课程调整"
    # Hold only the new cancellation. The reservation, history, operation and envelope are real.
    with trigger("m1.g1_outbox","after insert",f"""
        if new.aggregate_id='{rid}' and new.event_type='ReservationCancelled' then
            update m1.g1_operation set status='RETRY_WAIT',next_retry_at=now()+interval '1 hour'
                where operation_id=new.operation_id;
        end if;"""):
        cancelled = http(path+"/cancel",owner,dict(expectedVersion=booking["version"],reason=reason))
    assert cancelled["status"] == "CANCELLED_USER" and cancelled["version"] == "2"
    assert cancelled["cancelReason"] == reason and cancelled["cancelledAt"]

    def decision():
        # Ignore delivery bookkeeping and the separate recovery audit, never the original event.
        snapshot = sql(f"""select json_build_array(r,
            (select json_agg(h order by h.version) from m1.reservation_history h where h.reservation_id=r.id),
            p.operation_id,p.request_digest,o.id,o.event_id,o.aggregate_version,o.payload)
            from m1.reservation r join m1.g1_operation p on p.source_id=r.id and p.source_type='PERSONAL'
            join m1.g1_outbox o on o.operation_id=p.operation_id and o.aggregate_id=r.id
            where r.id='{rid}' and o.event_type='ReservationCancelled'""")
        print("CHECK cancellation snapshot", sha256(snapshot.encode()).hexdigest())
        return json.loads(snapshot)

    before = decision()
    row, history, op, digest, _, event, version, envelope = before
    assert row["version"] == version == 2 and row["status"] == "CANCELLED_USER" and row["cancel_reason"] == reason
    assert [(h["version"],h["to_status"]) for h in history] == [(1,"RESERVED"),(2,"CANCELLED_USER")]
    assert history[-1]["from_status"] == "RESERVED" and history[-1]["reason"] == reason
    source = dict(type="PERSONAL",id=str(rid))
    assert digest and envelope["operationId"] == op and envelope["eventId"] == event
    assert envelope["aggregate"] == source and envelope["aggregateVersion"] == str(version)
    assert envelope["payload"]["status"] == row["status"] and envelope["payload"]["reason"] == reason
    endpoint = "operations/"+str(UUID(op))
    original = http(endpoint,operator)
    assert original["id"] == original["operationId"] == op and original["actorId"] == booking["ownerId"]
    assert original["source"] == source and original["status"] == "RETRY_WAIT" and original["version"] == "1"
    result = http("admin/"+endpoint+"/retry",operator,cmd)
    assert result["status"] == "PENDING" and result["version"] == "2" and not result["nextRetryAt"]
    for field in ("id","operationId","source","acceptedAt","actorId","result","phase","statusUrl"):
        assert original[field] == result[field]
    assert decision() == before
    assert sql(f"select reason from m1.g1_operation_retry where operation_id='{UUID(op)}'") == cmd["reason"]
    # The worker can advance the operation immediately after the retry commits.
    wait(lambda:sql(f"""select count(*) from m1.g1_outbox where event_id='{UUID(event)}'
                        and delivered_at is not null""") == "1",60,"original cancellation delivered")
    settled = http(endpoint,operator)
    assert settled["status"] == "SUCCEEDED" and settled["result"]["resultVersion"] == str(version)
    assert decision() == before and http(path,owner) == cancelled
    print("CHECK original cancellation",rid,event,"source version",version,"operation",op,"1 -> 2")
    passed("L05-01")


def retry_after_expiry(op, operator, path, cmd):
    # Wait for the real UPDATE to block before starting the five-second expiry window.
    with subprocess.Popen(["docker","compose","exec","-T","postgres","psql","-XqAt",
            "-v","ON_ERROR_STOP=1","-U","postgres","-d","campus"],
            text=True,stdin=subprocess.PIPE,stdout=subprocess.PIPE) as locker:
        locker.stdin.write(f"begin;select id from m1.g1_operation where id='{UUID(op)}' for update;\n")
        locker.stdin.flush()
        assert locker.stdout.readline().strip()==op
        with ThreadPoolExecutor(1) as pool:
            future=pool.submit(http,path,operator,cmd)
            try:
                wait(lambda:sql("select count(*) from pg_stat_activity where wait_event_type='Lock' "
                     "and lower(trim(query)) like 'update g1_operation set status=%'")!='0',5)
                time.sleep(5.25)
            finally:
                locker.stdin.write("rollback;\n\\q\n")
                locker.stdin.flush()
            result=future.result(timeout=12)
        assert locker.wait(timeout=5)==0
    print("CHECK blocked UPDATE beyond both authorization lifetimes; recovery succeeded once")
    return result


def main():
    setup(__file__)
    ops, owner, other = map(login, ("ops","student","other"))
    day = (datetime.now(TZ)+timedelta(days=1)).replace(hour=10,minute=0,second=0,microsecond=0)
    rooms = {i["room"]["code"]:i["room"]["id"] for i in call(params("rooms",dict(period(day),area="东区")),owner)["items"]}
    r, r2 = rooms["TEST-1"],rooms["TEST-2"]
    subject = g5("auth/me",owner)
    actor = subject["userId"]
    assert not any(i["action"].startswith("operation:") for i in subject["grants"])
    both, restrict = two_rooms(ops, (r,r2), "operation:read")
    reader = scoped(ops,r,"operation:read")
    operator = scoped(ops,r,"operation:read","operation:recover")
    def counts(who):
        return call("admin/metrics",who)["operations"]
    wait(lambda:counts(both)["pendingCount"] == 0 and counts(both)["outboxCount"] == 0,60)
    oid, = synthetic(r, actor, "BLOCKED")
    endpoint = "operations/"+oid
    view = http(endpoint,owner)
    assert view["id"] == oid and view["actorId"] == actor and view["allowedActions"] == []
    http(endpoint,other,status=404,code="NOT_FOUND",hidden=[actor,oid])
    passed("L04-02")
    out = uid()
    sql(f"""insert into m1.g1_outbox(id,event_id,event_type,aggregate_id,aggregate_version,room_id,
        occurred_at,payload,operation_id) select '{out}',gen_random_uuid(),'AuditRecorded',source_id,
        1,room_id,clock_timestamp()-interval '120 seconds','{{}}'::jsonb,id from m1.g1_operation where id='{oid}'""")
    metrics = http("admin/metrics",both)["operations"]
    assert (metrics["pendingCount"],metrics["attentionCount"],metrics["outboxCount"]) == (1,1,1)
    ref = metrics["oldestPendingRef"]
    assert ref["kind"] == "OUTBOX" and ref["id"] == out
    assert metrics["oldestPendingAgeSeconds"] == metrics["oldestOutboxAgeSeconds"] == 120
    passed("L04-03")
    query = "admin/operations?ownerGroup=G1&status=BLOCKED"
    assert [i["id"] for i in http(query,both)["items"]] == [oid]
    outside = restrict()
    assert http(query,outside,hidden=[oid,out])["total"] == 0
    metrics = http("admin/metrics",outside,hidden=[oid,out])["operations"]
    assert metrics["pendingCount"] == metrics["attentionCount"] == metrics["outboxCount"] == 0
    assert metrics["oldestPendingRef"] is None and metrics["oldestPendingAgeSeconds"] is None
    passed("L04-04")
    # The projection-only record must never be dispatched; retries below use separate operations.
    cmd = dict(expectedVersion="1",reason="依赖已恢复")
    http("admin/"+endpoint+"/retry",reader,cmd,403,"FORBIDDEN")
    assert http(endpoint,owner) == view
    assert sql(f"select count(*) from m1.g1_operation_retry where operation_id='{oid}'") == "0"
    passed("L05-02")
    for state, tag in (("BLOCKED","L05-03"),("RETRY_WAIT","L05-04"),("RUNNING","L05-05"),("SUCCEEDED","L05-06")):
        op, = synthetic(r,actor,state)
        path = "operations/"+op
        record = http(path,operator)
        retry = "admin/"+path+"/retry"
        assert record["status"] == state and record["version"] == "1"
        if state in ("RUNNING","SUCCEEDED"):
            http(retry,operator,cmd,409,"STATE_CONFLICT")
            assert http(path,operator) == record
            assert sql(f"select count(*) from m1.g1_operation_retry where operation_id='{op}'") == "0"
        else:
            result = retry_after_expiry(op,operator,retry,cmd) if state=="BLOCKED" else http(retry,operator,cmd)
            assert result == http(path,operator) and result["version"] == "2" and result["status"] == "PENDING"
            for field in ("id","operationId","source","acceptedAt","actorId","result","phase","statusUrl"):
                assert record[field] == result[field]
            assert not result["needsAttention"] and not result["nextRetryAt"]
            assert sql(f"select count(*) from m1.g1_operation_retry where operation_id='{op}' and reason='依赖已恢复'") == "1"
        passed(tag)

    # Use exactly one shared timestamp for G1/G4 test rows.
    def batch(group):
        return synthetic(r,actor,"RETRY_WAIT",101,group,"date_trunc('second',now())-interval '1 day'")
    left, right = batch("G1"), batch("G4")
    stamp = sql(f"select created_at from m1.g1_operation where id='{left[0]}'")
    sql(f"""update m1.g4_operation set created_at='{stamp}',updated_at='{stamp}',accepted_at='{stamp}'
             where id in ({','.join("'" + i + "'" for i in right)})""")
    ids = []
    created = set()
    for n, length in ((1,100),(2,100),(3,2)):
        page = http(params("admin/operations",dict(roomId=r,status="RETRY_WAIT",page=n,pageSize=100)),reader)
        assert page["total"] == 202 and page["page"] == n and len(page["items"]) == length
        ids += [item["id"] for item in page["items"]]
        created.update(item["createdAt"] for item in page["items"])
        for item in page["items"]:
            assert item["ownerGroup"] == ("G1" if item["id"] in left else "G4")
    assert ids == sorted(left+right) and len(created)==1
    passed("L04-01")
    retry_cancellation(owner,operator,r,day,cmd)


if __name__ == "__main__":
    main()
