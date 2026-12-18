"""Fresh lab (after demo + due). Real services, deterministic PG m1 business time, real elapsed timers."""
from clock_lab import *
from concurrent.futures import ThreadPoolExecutor

def observe(anchor,row):
    samples=[]
    for second in range(91):
        time.sleep(max(0,anchor.timestamp()+second-time.time()))
        elapsed=time.time()-anchor.timestamp()
        snapshot=sql(f"""select (select count(*) from m1.lab_ticks),
           coalesce(o.event_id::text,'-'),coalesce(n.id::text,'-')
           from (select 1) base left join m1.g1_outbox o on o.aggregate_id='{row["id"]}'
           and o.event_type='{early}' left join m3.g6_notification n using(event_id)""")
        count,event,nid=snapshot.split('|')
        inbox=mailbox('messages?limit=500')['messages']
        received=sum(m['MessageID'].split('@')[0]==nid for m in inbox)
        assert received<=1 and abs(elapsed-second)<1
        print('BUDGET tick',second,round(elapsed,3),count,row['id'],event,nid,received,flush=True)
        samples.append((event,nid,received))
    return samples


early='ReservationReminderEarly'
late='ReservationReminderLate'
def eligibility(row,e,kind,headers=None,status=200):
    path='/internal/reservations/'+row['id']+'/notification-eligibility?eventId='+e+'&eventType='+kind
    if headers:return api(1,path,headers,expected=status)
    return internal(1,path,'G1_SERVICE_G6_TOKEN',expected=status)

def elapsed(row,kind,words,addr,due):
    event=wait(lambda:event_for(row,kind),35,'event '+kind)
    received=mail(event,addr,words)
    lag=(received-due).total_seconds()
    assert 0<=lag<=60,lag
    print(kind,'trigger',due.isoformat(),'received',received.isoformat(),'seconds',lag,flush=True)
    return event

def book_time(start):
    t=start-timedelta(minutes=15)
    at(t-timedelta(seconds=100),True)
    # Restart so the first normal scan follows the lab clock, not an earlier fixture.
    compose('restart','-t','3','reservation')
    ready(1)
    user,other,room=map(login,('student','other','room'))
    row=post(user,start,'TEST-1-2')
    r2=post(other,start,'TEST-1-3')
    assert sql("select count(*) from m1.reservation where start_at='"+start.isoformat()+"' and created_at<start_at-interval '15 minutes'")=='2'
    # A statement trigger records the start of each real reconcile, even if there are no pending operations.
    sql("""create table if not exists m1.lab_ticks(t timestamptz);
    truncate m1.lab_ticks; grant insert on m1.lab_ticks to app_m1;
    create or replace function m1.lab_tick() returns trigger language plpgsql as $$
    begin if current_query() like '%from reservation r where o.category%' then
    insert into m1.lab_ticks values(pg_catalog.clock_timestamp()); end if; return null; end $$;
    create or replace trigger scan_tick before update on m1.g1_operation for each statement execute function m1.lab_tick();""")
    assert sql("select scan_interval_seconds from m2.business_config")=='10'
    at(t-timedelta(seconds=30),True)
    anchor=datetime.fromtimestamp(float(sql('select extract(epoch from tick) from m1.lab_clock')),tz)
    trigger=anchor+timedelta(seconds=30)
    monitor=ThreadPoolExecutor(max_workers=1)
    window=monitor.submit(observe,anchor,row)
    monitor.shutdown(wait=False)
    words=[row["roomName"],row["seatCode"],row["id"],start.strftime("%H:%M:%S"),
           (start+timedelta(hours=1)).strftime("%H:%M:%S"),(start+timedelta(minutes=15)).strftime("%H:%M:%S"),'/checkin']
    e=elapsed(row,early,words,"g1student@example.test",trigger)
    passed("E01-04")
    other_event=wait(lambda:event_for(r2,early))
    x=eligibility(row,e,early)
    assert x['allowed'] and x['currentStatus']=='RESERVED' and x['asOf'] and 'reason' in x
    passed("I01-01")
    assert eligibility(row,e,early,user,403)=='FORBIDDEN'
    passed("I01-02")
    assert eligibility(row,other_event,early,status=404)=='NOT_FOUND'
    print("CHECK mismatched event refused")
    code=call("rooms/"+r2["roomId"]+"/display-code",room)['code']
    assert call("reservations/"+r2["id"]+"/check-in",other,dict(roomCode=code,expectedVersion=r2['version']))['status']=='CHECKED_IN'
    assert not eligibility(r2,other_event,early)['allowed']
    read=sql(f"""select extract(epoch from i.accepted_at-(r.processed_at-l.t+l.tick)),
       extract(epoch from a.attempted_at),extract(epoch from (r.processed_at-l.t+l.tick))
       from m1.g1_reminder r join m1.g1_outbox o on r.reservation_id=o.aggregate_id
       join m3.g6_inbox i using(event_id) join m3.g6_notification n using(event_id)
       join m3.g6_delivery_attempt a on a.notification_id=n.id cross join m1.lab_clock l
       where o.event_id='{e}' and a.outcome='ACCEPTED'""")
    handoff,sent,processed=map(float,read.split('|'))
    assert 0<=handoff<=5,handoff
    print('processing through G6 receipt (upper bound)',handoff)
    passed('BUDGET-03')
    lag=mail(e,'g1student@example.test').timestamp()-sent
    print('attempt through delivery',lag)
    assert -0.002<=lag<=15
    passed('BUDGET-04')
    samples=window.result(timeout=75)
    assert len(samples)==91 and samples[-1][0]==e and samples[-1][2]==1
    assert all(k in ('-',e) and n in ('-',samples[-1][1]) for k,n,r in samples)
    ticks=list(map(float,sql("select extract(epoch from t) from m1.lab_ticks where t>=(select tick from m1.lab_clock) order by t").splitlines()))
    assert ticks and ticks[0]-anchor.timestamp()<=30 and anchor.timestamp()+90-ticks[-1]<=30
    print('scan starts',ticks,'processing',processed)
    assert len(ticks)>=3 and all(0 < b-a<=30 for a,b in zip(ticks,ticks[1:]))
    passed('BUDGET-01')
    upper=processed+handoff-max(x for x in ticks if x<=processed)
    assert 0<=upper<=10
    print('scan through G6 receipt (upper bound)',upper)
    passed('BUDGET-02')
    wait(lambda:datetime.now(tz)>trigger+timedelta(seconds=60),65)
    assert event_for(row,early)==e
    at(start+timedelta(minutes=10),True)
    trigger=datetime.fromtimestamp(float(sql('select extract(epoch from tick) from m1.lab_clock')),tz)
    e2=elapsed(row,late,words+['5 分钟'],'g1student@example.test',trigger)
    assert e!=e2
    passed('E02-06')
    wait(lambda:len(sql("select t from m1.lab_ticks where t>(select tick from m1.lab_clock) order by t").splitlines())>=2,35)
    assert not event_for(r2,late)
    wait(lambda:sql("select count(*) from m1.g1_outbox where delivered_at is null")=='0')
    time.sleep(61)
    assert not event_for(r2,late)
    passed("E02-02")
    at(start+timedelta(minutes=15),True)
    trigger=datetime.fromtimestamp(float(sql('select extract(epoch from tick) from m1.lab_clock')),tz)
    e3=elapsed(row,'ReservationCancelled',[row["id"],row["seatCode"],'逾期未签到','已记录一次违约'],'g1student@example.test',trigger)
    assert sql(f"select count(*) from m1.violation where reservation_id='{row['id']}'")=='1'
    print("CHECK E03-04 NO_SHOW")
    passed("E03-04")

if __name__=='__main__':
    clock()
    book_time((datetime.now(tz)+timedelta(days=int(os.environ.get('OFFSET','2')))).replace(hour=9,minute=0,second=0,microsecond=0))
