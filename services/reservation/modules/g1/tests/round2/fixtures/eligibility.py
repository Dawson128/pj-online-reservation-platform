"""Real G1/G5/G6. Postpone only the test event leases, never change their outcomes."""
from notice_clock import *

def release(e):
    assert sql(f"update m3.g6_operation set next_retry_at=now() where event_id='{e}' and status='PENDING' returning attempt_count")=='0'

def route(e):
    return sql(f"select status from m3.g6_operation where event_id='{e}'")

def pending(r,k):
    e=wait(lambda:event_for(r,k))
    wait(lambda:route(e)=='PENDING')
    UUID(e)
    return e

def not_sent(e):
    assert sql(f"select count(*) from m3.g6_notification where event_id='{e}' and (status='SENT' or attempt_count>0)")=='0'
    assert all(e not in mailbox('message/'+m['ID'])['Text'] for m in mailbox('messages?limit=500')['messages'])

def suppressed(r,e,kind,status):
    x=eligibility(r,e,kind)
    assert not x['allowed'] and x['currentStatus']==status
    print('ineligible',e,status,x['asOf'])
    release(e)
    wait(lambda:route(e)=='SUCCEEDED')
    assert sql(f"select status from m3.g6_notification where event_id='{e}'")=='SKIPPED_SCOPE'
    not_sent(e)

def rescan():
    compose('restart','-t','3','reservation')
    ready(1)
    sql("truncate m1.lab_ticks")
    wait(lambda:int(sql('select count(*) from m1.lab_ticks'))>=2,40)
    wait(lambda:sql('select count(*) from m1.g1_outbox where delivered_at is null')=='0')

def main():
    clock()
    if not sql("select id from m2.account where user_code='g1race1'"):
        sql('insert into m2.account'+Path('infra/test/g1/scale.sql').read_text().split('insert into m2.account')[1].split('set search_path')[0])
    start=(datetime.now(tz)+timedelta(days=int(os.environ.get('OFFSET','3')))).replace(hour=9,minute=0,second=0,microsecond=0)
    when=start-timedelta(minutes=15)
    at(when)
    sql("""create table if not exists m1.lab_ticks(t timestamptz);
    grant insert on m1.lab_ticks to app_m1;
    create or replace function m1.lab_tick() returns trigger language plpgsql as $$
    begin if current_query() like '%from reservation r where o.category%' then
    insert into m1.lab_ticks values(pg_catalog.clock_timestamp()); end if; return null; end $$;
    create or replace trigger scan_tick before update on m1.g1_operation for each statement execute function m1.lab_tick();
    create or replace function m3.lab_hold() returns trigger language plpgsql as $$
    begin if (select envelope->>'eventType' like 'ReservationReminder%' from m3.g6_inbox where event_id=new.event_id)
      then new.next_retry_at=now()+interval '2 hours';end if; return new;end $$;
    create or replace trigger hold_for_check before insert on m3.g6_operation for each row execute function m3.lab_hold();""")
    u=[login('race'+str(i)) for i in range(1,7)]
    room=login('room')
    a,b,c,d=[post(u[i],start,'TEST-1-'+str(i+1)) for i in range(4)]
    at(when+timedelta(milliseconds=1))
    f=post(u[4],start,'TEST-1-5')
    # A different start will jump from before LATE directly to the deadline.
    g=post(u[5],start+timedelta(hours=1),'TEST-1-6')
    assert sql(f"select extract(milliseconds from created_at-(start_at-interval '15 minutes'))::int from m1.reservation where id='{f['id']}'")=='1'
    assert sql(f"select created_at=start_at-interval '15 minutes' from m1.reservation where id='{a['id']}'")=='t'
    at(when+timedelta(milliseconds=1),True)
    compose("restart","-t","3","reservation")
    ready(1)
    ea,eb,ec,ed=[pending(r,early) for r in (a,b,c,d)]
    rescan()
    assert event_for(a,early)==ea and not event_for(f,early)
    passed('E01-03')
    began=time.monotonic()
    code=call("rooms/"+b["roomId"]+"/display-code",room)['code']
    assert call("reservations/"+b["id"]+"/check-in",u[1],dict(roomCode=code,expectedVersion=b['version']))['status']=='CHECKED_IN'
    cancel(u[2],c)
    suppressed(b,eb,early,'CHECKED_IN')
    suppressed(c,ec,early,'CANCELLED_USER')
    # Inject a valid envelope with a mismatched original event identity, after receipt.
    assert eligibility(a,ed,early,status=404)=='NOT_FOUND'
    sql(f"""update m3.g6_inbox set envelope=jsonb_set(jsonb_set(jsonb_set(envelope,
     '{{aggregate,id}}','"{a['id']}"'),'{{audit,source,id}}','"{a['id']}"'),'{{payload,reservationId}}','"{a['id']}"')
     where event_id='{ed}'""")
    release(ed)
    wait(lambda:route(ed) in ('BLOCKED','RETRY_WAIT'))
    assert sql(f"select error from m3.g6_operation where event_id='{ed}'").startswith('发送前复验失败')
    not_sent(ed)
    compose('stop','-t','3','reservation')
    release(ea)
    wait(lambda:route(ea)=='RETRY_WAIT')
    not_sent(ea)
    compose('start','reservation')
    ready(1)
    base=[a['id'],a['roomName'],a['seatCode'],'09:00:00','10:00:00','09:15:00','/checkin']
    mail(ea,'race1@example.test',base)
    assert int(sql(f"select attempt_count from m3.g6_operation where event_id='{ea}'"))>=2
    passed('I01-04','E01-01')
    time.sleep(max(0,61+began-time.monotonic()))
    assert not event_for(f,early)
    for e in (eb,ec,ed):not_sent(e)
    print('CHECK I01-05 I01-06 EARLY')
    passed('I01-03','E01-02')
    at(start+timedelta(minutes=10),True)
    l1=pending(a,late)
    l2=pending(f,late)
    release(l1)
    mail(l1,'race1@example.test',base+['5 分钟'])
    passed('E02-01')
    rescan()
    assert event_for(a,late)==l1 and not event_for(c,late)
    passed('E02-05')
    sql(f"""insert into m1.g1_operation(id,source_type,source_id,room_id,scope_kind,category,operation_id,
       status,request_digest,attempt_count,next_retry_at,status_url)
       select gen_random_uuid(),'PERSONAL',id,room_id,'ROOM','RESOURCE',gen_random_uuid(),'RETRY_WAIT',
       repeat('a',64),1,start_at+interval '2 hours','/lab' from m1.reservation where id='{f['id']}'""")
    at(start+timedelta(minutes=15))
    suppressed(f,l2,late,'RESERVED')
    at(start+timedelta(minutes=75),True)
    rescan()
    wait(lambda:sql(f"select status from m1.reservation where id='{g['id']}'")=='CANCELLED_NO_SHOW')
    time.sleep(61)
    assert not event_for(g,late) and not event_for(c,late)
    not_sent(l2)
    passed('I01-07','E02-03','E02-04')

if __name__=='__main__':main()
