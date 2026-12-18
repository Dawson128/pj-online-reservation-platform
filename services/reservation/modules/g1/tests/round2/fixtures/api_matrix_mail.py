"""Isolated Compose fixture for notification routing. Run after all other scripts.
The G1 cancellation travels over real HTTP. An INSERT trigger establishes G6's
synthetic RETRY_WAIT precondition; real G6 retry and delivery resume after testing.
"""
from api_matrix import (TZ, call, datetime, http, login, os, params, passed, period,
                        setup, timedelta, uid)
from api_matrix_operations import two_rooms
from api_matrix_audit import g6
from clock_lab import at, clock, compose, ready, sql, wait
from pathlib import Path
from uuid import UUID


def main():
    setup(__file__)
    clock()
    ops, room, owner = map(login, ("ops","room","student"))
    day = (datetime.now(TZ) + timedelta(days=3)).replace(hour=13,minute=0,second=0,microsecond=0)
    q = period(day)
    seat = next(s["seat"] for s in call(params("seats",dict(q,area="东区",pageSize=100)),owner)["items"]
                if s["seat"]["code"].startswith("TEST-2-"))
    rid = seat["roomId"]
    r2 = http("admin/rooms",room,dict(code=uid(), name="通知范围对照", type="CLASSROOM",
              location="四号楼",area="路由测试",capacity=1,schoolWide=True,deptId=None),201)["id"]
    reviewer, reduce = two_rooms(ops,(rid,r2),"notification:read")
    wait(lambda:g6("admin/metrics",reviewer)["notifications"]["oldestPendingRef"] is None,60)
    now = datetime.now(TZ).replace(microsecond=0)
    old = now - timedelta(seconds=7200)
    cfg = Path(os.environ["TARGET"])/"api-mail-clock.yaml"
    cfg.write_text('services:\n  maintenance:\n    environment:\n      SPRING_DATASOURCE_URL: "jdbc:postgresql://postgres:5432/campus?currentSchema=m3,pg_catalog"\n')
    sql(f"""create or replace function m3.clock_timestamp() returns timestamptz language sql volatile
            as $$ select '{now.isoformat()}'::timestamptz $$;
            create or replace function m3.transaction_timestamp() returns timestamptz language sql stable
            as $$ select '{now.isoformat()}'::timestamptz $$;""")
    previous = os.environ["COMPOSE_FILE"]
    os.environ["COMPOSE_FILE"] = previous+":"+str(cfg)
    route = None
    try:
        compose("up","-d","--no-deps","--wait","maintenance")
        ready(3)
        at(old-timedelta(minutes=1))
        row = http("reservations",owner,dict(q,seatId=seat["id"]),201)
        at(old)
        sql(f"""create or replace function m3.lab_defer_route() returns trigger language plpgsql as $$
              begin
                if exists(select from m3.g6_inbox where event_id=new.event_id
                          and envelope#>>'{{aggregate,id}}'='{UUID(row["id"])}'
                          and envelope->>'eventType'='ReservationCancelled') then
                    new.status='RETRY_WAIT'; new.attempt_count=1;
                    new.created_at=m3.clock_timestamp()-interval '60 seconds';
                    new.failed_since=m3.clock_timestamp()-interval '30 seconds';
                    new.updated_at=new.failed_since;
                    new.next_retry_at=now()+interval '1 day'; new.error='合成重试等待';
                end if;
                return new;
              end $$;
              create or replace trigger lab_defer_route before insert on m3.g6_operation
              for each row execute function m3.lab_defer_route();""")
        cancelled = http("reservations/"+row["id"]+"/cancel",owner,
                         dict(expectedVersion=row["version"],reason="通知路由测试"))
        assert cancelled["status"] == "CANCELLED_USER"
        source = wait(lambda:sql(f"""select event_id from m1.g1_outbox where aggregate_id='{UUID(row["id"])}'
                     and event_type='ReservationCancelled' and delivered_at is not null"""),60)
        route = str(UUID(sql(f"""select id from m3.g6_operation where event_id='{UUID(source)}'
                     and status='RETRY_WAIT' and room_id='{UUID(rid)}'""")))
        result = g6("admin/metrics",reviewer)
        assert datetime.fromisoformat(result["asOf"]) == now and result["operations"] is None
        pending = result["notifications"]
        ref = pending["oldestPendingRef"]
        assert pending["oldestPendingAgeSeconds"] == 7200 and ref["kind"] == "NOTIFICATION_ROUTE"
        assert datetime.fromisoformat(ref["since"]) == old
        assert ref["id"] == route and ref["detailUrl"] == "/api/m3/operations/"+route
        detail = ref["detailUrl"][len("/api/m3/"):]
        item = g6(detail,reviewer)
        assert item["eventId"] == source and item["status"] == "RETRY_WAIT"
        assert sql(f"""select count(*) from m3.g6_operation where room_id in ('{UUID(rid)}','{UUID(r2)}')
                       and status<>'SUCCEEDED'""")=="1"
        passed("MAIL-09")
        query = "admin/operations?category=NOTIFICATION_ROUTE"
        assert route in {i["id"] for i in g6(query,reviewer)["items"]}
        remaining = reduce()
        after = g6(query,remaining,hidden=[route,source,rid])
        assert after["total"] == 0 and not after["items"]
        reduced = g6("admin/metrics",remaining,hidden=[route,source,rid])["notifications"]
        assert reduced["oldestPendingAgeSeconds"] is None and reduced["oldestPendingRef"] is None
        g6(detail,remaining,status=404,code="NOT_FOUND",hidden=[route,source,rid])
        passed("MAIL-10")
    finally:
        at(datetime.now(TZ),True)
        sql("drop trigger if exists lab_defer_route on m3.g6_operation; drop function if exists m3.lab_defer_route();")
        os.environ["COMPOSE_FILE"] = previous
        compose("up","-d","--no-deps","--wait","maintenance")
        ready(3)
        sql("drop function if exists m3.transaction_timestamp();drop function if exists m3.clock_timestamp()")
        if route:
            sql(f"update m3.g6_operation set next_retry_at=now() where id='{route}' and status='RETRY_WAIT'")
            wait(lambda:sql(f"select status from m3.g6_operation where id='{route}'")=="SUCCEEDED",60)
            print("CHECK real routing resumed after fixture release")


if __name__ == "__main__":
    main()
