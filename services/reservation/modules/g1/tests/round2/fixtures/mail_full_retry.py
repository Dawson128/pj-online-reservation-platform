"""Dedicated g1verifyN containers only. Real Mailpit RCPT rejection and G6 deliveries."""
from lab import *

def chaos(percent):
    state=mailbox('chaos')
    state['Recipient']={'ErrorCode':451,'Probability':percent}
    url='http://127.0.0.1:'+os.environ['MAIL_PORT']+'/api/v1/chaos'
    req=request.Request(url,headers={'Content-Type':'application/json'},method='PUT',data=json.dumps(state).encode())
    assert request.urlopen(req,timeout=8).status==200
    assert mailbox('chaos')==state
    print('Mailpit SMTP RCPT 451 percent',percent,flush=True)

def configure(ops,limit):
    current=api(2,'/api/m2/admin/config',ops)
    values={**current['values'],'notificationRetryLimit':limit}
    updated=api(2,'/api/m2/admin/config',ops,dict(expectedVersion=current['version'],values=values),verb='PATCH')
    assert updated['values']==values
    print('config',updated['version'],'retryLimit',limit,flush=True)
    return updated['version']

def make_cancel(user,idx):
    start=(datetime.now(tz)+timedelta(days=3)).replace(hour=9,minute=0,second=0,microsecond=0)
    row=post(user,start,'TEST-1-'+str(idx))
    result=call('reservations/'+row['id']+'/cancel',user,dict(expectedVersion=row['version'],reason='本机通知验证'))
    assert result['status']=='CANCELLED_USER'
    e=event_for(row,'ReservationCancelled')
    UUID(e)
    print('E03',e,'R50',row['id'],'trace',sql(f"select payload->>'traceId' from m1.g1_outbox where event_id='{e}'"),flush=True)
    return e

def original(e):
    UUID(e)
    return json.loads(sql(f"select payload from m1.g1_outbox where event_id='{e}'"))

def still_cancelled(e):
    row=original(e)['aggregate']['id']
    UUID(row)
    assert sql(f"select count(*) from m1.reservation where id='{row}' and status='CANCELLED_USER'")=='1'
    assert sql(f"select count(*) from m1.g1_outbox where aggregate_id='{row}' and event_type='ReservationCancelled'")=='1'

def facts(events):
    for e in events:UUID(e)
    ids=','.join("'"+e+"'" for e in events)
    return json.loads(sql(f"""select coalesce(json_object_agg(event_id,x),'{{}}') from
       (select o.event_id,o.retry_limit,o.config_version,n.status,n.id,n.attempt_count,n.batch_count,n.recipient_id,n.version,
          (select json_agg(a.outcome order by sequence) from m3.g6_delivery_attempt a where a.notification_id=n.id) attempts
          from m3.g6_operation o join m3.g6_notification n using(event_id) where o.event_id in ({ids})) x"""))

def deliveries(nid):
    return [m for m in mailbox('messages?limit=500')['messages'] if m['MessageID'].split('@')[0]==nid]

def first(e,limit,version):
    def attempted():
        d=facts([e]).get(e)
        return d if d and d['attempts']==['FAILED'] else None
    d=wait(attempted,50,'first failed delivery')
    assert d['retry_limit']==limit and str(d['config_version'])==version
    assert d['status']==('FAILED' if not limit else 'QUEUED')
    print('first',e,d['id'],d['status'],flush=True)

def reject():
    user,ops=login('student'),login('ops')
    old=api(2,'/api/m2/admin/config',ops)
    assert old['values']['notificationRetryLimit']==5
    chaos(100)
    cfg=old['version']
    a=make_cancel(user,6)
    first(a,5,cfg)
    one=configure(ops,1)
    b=make_cancel(user,11)
    first(b,1,one)
    zero=configure(ops,0)
    c=make_cancel(user,12)
    first(c,0,zero)
    events=[a,b,c]
    start=time.monotonic()
    for second in range(371):
        time.sleep(max(0,start+second-time.monotonic()))
        prior=time.monotonic()-start
        data=facts(events)
        assert len(data)==3
        assert mailbox('chaos')['Recipient']=={'Probability':100,'ErrorCode':451}
        ids={v['id'] for v in data.values()}
        assert len(ids)==3
        assert not any(m['MessageID'].split('@')[0] in ids for m in mailbox('messages?limit=500')['messages'])
        for e,limit,ver in zip(events,[5,1,0],[cfg,one,zero]):
            n=data[e]
            assert n['retry_limit']==limit and str(n['config_version'])==ver
            assert 1<=n['attempt_count']<=limit+1
            assert n['status'] in ('SENDING','QUEUED','FAILED')
            assert all(v in ('FAILED',None) for v in n['attempts'])
        print('observe',second,round(prior,2),'SMTP=451 received=0',*[data[e]['status']+'/'+str(data[e]['attempt_count']) for e in events],flush=True)
    for e,limit in [(b,1),(c,0)]:
        assert data[e]['status']=='FAILED' and data[e]['attempts']==['FAILED']*(limit+1)
        still_cancelled(e)
    print('WINDOW',*events,flush=True)
    passed('MAIL-11','MAIL-12')
    return events

def enable_chaos():
    # Bootstrap only on a new disposable fixture. Starting the test Mailpit container clears its in-memory inbox.
    path=Path(os.environ['TARGET'])/'mail-chaos.yaml'
    path.write_text('services:\n  mailpit:\n    environment:\n      MP_ENABLE_CHAOS: "true"\n')
    os.environ['COMPOSE_FILE']+=':'+str(path)
    compose('up','-d','--no-deps','--wait','mailpit')
    wait(lambda:'Recipient' in mailbox('chaos'),15,'Mailpit chaos enabled')

def install_clock():
    # Advance only the SQL now() used by G6 scheduling, not the host, user session or G5 authorization clocks.
    sql("""create table if not exists m3.mail_lab(delta interval not null);
      truncate m3.mail_lab; insert into m3.mail_lab values(interval '0');
      grant select on m3.mail_lab to app_m3;
      create or replace function m3.now() returns timestamptz language sql stable as $$
          select pg_catalog.now()+delta from m3.mail_lab $$""")
    path=Path(os.environ['TARGET'])/'mail-clock.yaml'
    path.write_text('services:\n  maintenance:\n    environment:\n      SPRING_DATASOURCE_URL: "jdbc:postgresql://postgres:5432/campus?currentSchema=m3,pg_catalog"\n')
    os.environ['COMPOSE_FILE']+=':'+str(path)
    compose('up','-d','--no-deps','--wait','maintenance')
    ready(3)

def reset_clock():
    assert sql("""update m3.mail_lab set delta=interval '0';select m3.now()=pg_catalog.now()""")=='t'
    print('CHECK m3.now() restored',flush=True)

def exhaust(a):
    install_clock()
    try:
        d=facts([a])[a]
        while d['attempt_count']<6:
            count=d['attempt_count']
            assert d['status']=='QUEUED' and d['attempts']==['FAILED']*count
            deadline=sql(f"""select extract(epoch from next_retry_at-updated_at)::int from m3.g6_notification where event_id='{a}'""")
            assert int(deadline)==[60,300,900,3600,3600][count-1]
            print('MAIL-06',a,'attempt',count,'scheduled delay',deadline,'SMTP=451',flush=True)
            assert mailbox('chaos')['Recipient']=={'Probability':100,'ErrorCode':451}
            sql(f"""update m3.mail_lab set delta=(select next_retry_at-pg_catalog.now()+interval '1 second'
                from m3.g6_operation where event_id='{a}')""")
            def done():
                n=facts([a])[a]
                return n if n['attempt_count']==count+1 and n['attempts']==['FAILED']*(count+1) else None
            d=wait(done,45,'SMTP rejection after deadline')
        assert d['status']=='FAILED' and d['retry_limit']==5 and d['batch_count']==6
        assert d['attempts']==['FAILED']*6
        assert sql(f"select next_retry_at is null from m3.g6_notification where event_id='{a}'")=='t'
        assert not deliveries(d['id'])
        still_cancelled(a)
        print('CHECK MAIL-06 failed=6 no next retry; original cancellation retained',flush=True)
        passed('MAIL-06')
    finally:reset_clock()

def details(m,nid):
    UUID(nid)
    return api(3,'/api/m3/admin/notifications/'+nid+'/attempts',m)

def manual(b):
    n=facts([b])[b]
    assert n['retry_limit']==1 and n['attempts']==['FAILED']*2
    assert n['status']=='FAILED' and not deliveries(n['id'])
    grants=grant('OPERATIONS_ADMIN',original(b)['roomId'],['notification:read','notification:retry'])
    try:
        m=login('review')
        prior=details(m,n['id'])['notification']
        assert prior['eventId']==b and prior['status']=='FAILED' and prior['retryCount']==1
        assert 'notification:retry' in prior['allowedActions']
        assert prior['recipientId']==n['recipient_id'] and prior['version']==str(n['version'])
        endpoint='/api/m3/admin/notifications/'+n['id']+'/retry'
        accepted=api(3,endpoint,m,dict(expectedVersion=prior['version'],reason='服务已恢复'))
        assert accepted['retryCount']==0 and accepted['eventId']==b and accepted['status']=='QUEUED'
        assert accepted['recipientId']==n['recipient_id']
        print('manual',b,n['id'],'versions',prior['version'],accepted['version'],'retryCount=0',flush=True)
        started=time.monotonic()
        final=None
        for tick in range(301):
            time.sleep(max(0,started+tick-time.monotonic()))
            elapsed=time.monotonic()-started
            assert abs(elapsed-tick)<1, (tick,elapsed)
            record=details(m,n['id'])
            notification=record['notification']
            msgs=deliveries(n['id'])
            assert notification['eventId']==b and notification['recipientId']==n['recipient_id']
            assert len(msgs)<=1 and record['attempts']['total']<=3
            if final is not None:
                assert notification==final['notification'] and len(msgs)==1
                assert record['attempts']['items']==final['attempts']['items']
            elif notification['status']=='SENT' and len(msgs)==1:
                final=record
            print('manual progress',tick,round(elapsed,3),b,n['id'],notification['status'],
                  record['attempts']['total'],len(msgs),flush=True)
        assert final is not None
        attempts=final['attempts']['items']
        assert [(x['sequence'],x['outcome']) for x in attempts]==[(3,'ACCEPTED'),(2,'FAILED'),(1,'FAILED')]
        assert final['notification']['retryCount']==0 and facts([b])[b]['batch_count']==1
        created=mail(b,'g1student@example.test',[original(b)['aggregate']['id']])
        print('received',b,'student',created.isoformat(),flush=True)
        still_cancelled(b)
        passed('MAIL-13')
        assert not final['notification']['allowedActions']
        result=api(3,endpoint,m,dict(expectedVersion=final['notification']['version'],reason='重复发起'),409)
        assert result=='STATE_CONFLICT'
        return final['notification']['version']
    finally:revoke(grants)

def finish(events):
    a,b,c=events
    try:exhaust(a)
    finally:
        chaos(0)
        configure(login('ops'),5)
    manual_observation(b)

def manual_observation(b):
    version=manual(b)
    before=facts([b])[b]
    # After two normal scan periods, observe a further full minute.
    for tick in range(81):
        if tick:time.sleep(1)
        assert len(deliveries(before['id']))==1
        if tick%10==0:
            assert facts([b])[b]==before and before['version']==int(version)
            print('SENT unchanged',b,tick,flush=True)
    passed('MAIL-08')

def main():
    enable_chaos()
    try:
        events=reject()
        finish(events)
    finally:
        chaos(0)
        configure(login('ops'),5)

if __name__=='__main__':main()
