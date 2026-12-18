"""Dedicated fresh demo.sql + due.sql fixture, only synthetic users. Never expose any credentials."""
from mail_full_retry import *
from mail_full_ops import snapshot
from contextlib import contextmanager
from http.client import HTTPConnection

@contextmanager
def trigger(table,action,statement):
    # These are temporary barriers/faults in disposable database copies, installed by the fixture owner.
    assert table in ('m1.g1_outbox','m3.g6_operation','m3.g6_delivery_attempt')
    schema=table.split('.')[0]
    sql(f"""create function {schema}.mail_fault() returns trigger language plpgsql as $$
            begin {statement} return new; end $$;
        create trigger mail_fault {action} on {table} for each row execute function {schema}.mail_fault();""")
    try:yield
    finally:sql(f"drop trigger mail_fault on {table}; drop function {schema}.mail_fault()")

def push(packet,status=200):
    return internal(3,'/internal/events','G6_SERVICE_G1_TOKEN',packet,status)

def duplicate():
    # Pause G1's automatic pickup only until the controlled sender has dropped its response.
    with trigger('m1.g1_outbox','after insert',"""
        if new.event_type='ReservationCancelled' then
            update m1.g1_operation set next_retry_at=now()+interval '12 seconds' where operation_id=new.operation_id;
        end if;"""):
        e=make_cancel(login('student'),1)
    packet=original(e)
    assert snapshot(e)[:4]==[False,'PENDING',0,0]
    conn=HTTPConnection('127.0.0.1',int(os.environ['M3_PORT']),timeout=5)
    try:
        conn.request('POST','/internal/events',body=json.dumps(packet).encode(),headers={
            'Authorization':'Bearer '+os.environ['G6_SERVICE_G1_TOKEN'],'Content-Type':'application/json'})
        wait(lambda:snapshot(e)[3:6]==[1,1,1],8,'inbox, operation and audit before response drop',.2)
        assert snapshot(e)[:3]==[False,'PENDING',0]
    finally:
        conn.close()  # Deliberately never read the committed response.
    assert push(packet)==dict(accepted=True,duplicate=True,eventId=e)
    modified=json.loads(json.dumps(packet))
    modified['payload']['reason']='不同的合成取消理由'
    assert push(modified,400)=='VALIDATION_ERROR'
    assert json.loads(sql(f"select envelope from m3.g6_inbox where event_id='{e}'"))==packet
    print('same ID altered payload HTTP 400, original envelope intact',e,flush=True)
    passed('MAIL-02')
    wait(lambda:snapshot(e)[0],55,'G1 confirmation after replay')
    received=mail(e,'g1student@example.test',[packet['aggregate']['id']])
    state=snapshot(e)
    assert state[1]=='SUCCEEDED' and state[3:6]==[1,1,1]
    assert json.loads(sql(f"select audit from m3.g6_audit_event where id='{e}'"))==packet['audit']
    assert facts([e])[e]['attempts']==['ACCEPTED']
    print('committed response discarded; duplicate=true; inbox/route/audit=1/1/1',e,received.isoformat(),flush=True)
    passed('MAIL-01')

def schema():
    with trigger('m1.g1_outbox','before insert',"""
        if new.event_type='ReservationCancelled' then
            new.payload=jsonb_set(new.payload,'{schemaVersion}','999999'::jsonb);
        end if;"""):
        e=make_cancel(login('student'),3)
    payload=original(e)
    assert payload['schemaVersion']==999999 and push(payload,400)=='VALIDATION_ERROR'
    wait(lambda:snapshot(e)[1]=='BLOCKED',45,'invalid envelope blocked')
    state=snapshot(e)
    assert not state[0] and state[3:6]==[0,0,0]
    assert sql(f"""select needs_attention and error_code='VALIDATION_ERROR' and p.next_retry_at is null
        from m1.g1_operation p join m1.g1_outbox o using(operation_id) where o.event_id='{e}'""")=='t'
    still_cancelled(e)
    print('schemaVersion=999999 HTTP 400 BLOCKED attention=true no receipt',e,flush=True)
    passed('MAIL-03')

def delayed(idx):
    with trigger('m3.g6_operation','before insert',"new.next_retry_at=now()+interval '10 seconds';"):
        event=make_cancel(login('student'),idx)
        wait(lambda:snapshot(event)[3]==1,40,'G6 intake')
    assert sql(f"select status from m3.g6_operation where event_id='{event}'")=='PENDING'
    return event

def verify_silence(e,seconds):
    seen=set()
    start=time.monotonic()
    for tick in range(seconds+1):
        time.sleep(max(0,start+tick-time.monotonic()))
        assert not facts([e])
        page=mailbox('messages?limit=500')
        assert page['total']<=500
        for item in page['messages']:
            if item['ID'] not in seen:
                assert e not in mailbox('message/'+item['ID'])['Text']
                seen.add(item['ID'])
        if tick%10==0:print('no notification or mail',e,tick,flush=True)

def outage():
    e=delayed(4)
    compose('pause','approval')
    try:
        wait(lambda:sql(f"select status from m3.g6_operation where event_id='{e}'")=='RETRY_WAIT',60,'recipient lookup postponed')
        assert sql(f"select error from m3.g6_operation where event_id='{e}'")=='无法完整解析收件人'
        wait(lambda:sql(f"select attempt_count>=2 and status='RETRY_WAIT' from m3.g6_operation where event_id='{e}'")=='t',60,'second routing failure')
        verify_silence(e,60)
        print('G5 paused RETRY_WAIT notification rows=0 inbox deliveries=0',e,flush=True)
    finally:
        compose('unpause','approval')
    resume_outage(e)

def resume_outage(e):
    cid=subprocess.check_output(['docker','compose','ps','-q','approval'],text=True).strip()
    assert re.fullmatch('[a-f0-9]{12,64}',cid)
    wait(lambda:subprocess.check_output(['docker','inspect','--format','{{.State.Health.Status}}',cid],text=True).strip()=='healthy',70,'approval management port')
    wait(lambda:snapshot(e)[7]=='SENT',150,'delivery after G5 restoration')
    created=mail(e,'g1student@example.test',[original(e)['aggregate']['id']])
    assert facts([e])[e]['attempts']==['ACCEPTED']
    print('lookup restored; one accepted',e,created.isoformat(),flush=True)
    passed('MAIL-04')

def disabled():
    ops=login('ops')
    e=delayed(5)
    packet=original(e)
    who=packet['payload']['ownerId']
    path='/api/m2/admin/accounts/'+who
    student=api(2,path,ops)
    assert student['enabled'] and student['userCode']=='g1student'
    inactive=api(2,path,ops,dict(expectedVersion=student['version'],enabled=False),verb='PATCH')
    ids=[]
    try:
        assert not inactive['enabled']
        reply=internal(2,'/internal/notification-recipients/query','G5_SERVICE_G6_TOKEN',
                       dict(purpose='NOTIFICATION_ROUTING',event=packet))
        assert reply['outcome']=='NO_ELIGIBLE_RECIPIENTS' and not reply['recipients']
        assert dict(userId=who,reason='ACCOUNT_DISABLED') in reply['excluded']
        wait(lambda:sql(f"select status from m3.g6_operation where event_id='{e}'")=='BLOCKED',45,'no recipient')
        ids=grant('OPERATIONS_ADMIN',packet['roomId'],['notification:read','notification:retry'])
        m=login('review')
        result=api(3,'/api/m3/admin/operations?needsAttention=true&sourceId='+packet['aggregate']['id'],m)
        item,=[x for x in result['items'] if x['eventId']==e]
        assert item['needsAttention'] and item['status']=='BLOCKED' and not facts([e])
        assert json.loads(sql(f"select excluded from m3.g6_operation where event_id='{e}'"))==reply['excluded']
        print('NO_ELIGIBLE_RECIPIENTS ACCOUNT_DISABLED BLOCKED attention=true',e,flush=True)
        verify_silence(e,80)
        passed('MAIL-05')
    finally:
        restored=api(2,path,ops,dict(expectedVersion=inactive['version'],enabled=True),verb='PATCH')
        assert restored['enabled']
        revoke(ids)

def crash():
    # The worker is killed after the SMTP server accepts DATA but while its result transaction remains uncommitted.
    with trigger('m3.g6_delivery_attempt','before update',"""
          if new.outcome='ACCEPTED' then perform pg_sleep(20); end if;"""):
        e=make_cancel(login('student'),7)
        def held():
            d=facts([e]).get(e)
            if not d or d['status']!='SENDING' or d['attempts']!=[None]:return None
            if len(deliveries(d['id']))!=1:return None
            return d if sql("select exists(select 1 from pg_stat_activity where usename='app_m3' and wait_event='PgSleep' and query like '%g6_delivery_attempt%')")=='t' else None
        record=wait(held,60,'SMTP receipt with uncommitted result',.2)
        print('SMTP received=1; G6 SENDING, result uncommitted; stopping worker',e,flush=True)
        compose('kill','-s','SIGKILL','maintenance')
    compose('start','maintenance')
    ready(3)
    nid=record['id']
    wait(lambda:facts([e])[e]['status']=='UNKNOWN',75,'lease recovery')
    assert facts([e])[e]['attempts']==['UNKNOWN']
    ids=grant('OPERATIONS_ADMIN',original(e)['roomId'],['notification:read','notification:retry'])
    try:
        m=login('review')
        first=details(m,nid)
        assert first['notification']['lastDeliveryOutcome']=='UNKNOWN'
        assert first['attempts']['items'][0]['possibleDuplicate']
        assert '可能重复' in first['notification']['error']['message']
        print('recovered UNKNOWN possibleDuplicate=true',e,flush=True)
        wait(lambda:facts([e])[e]['status']=='SENT',100,'automatic recovery delivery')
        final=details(m,nid)
        assert [(d['sequence'],d['outcome'],d['possibleDuplicate']) for d in final['attempts']['items']]==[
            (2,'ACCEPTED',True),(1,'UNKNOWN',True)]
        messages=deliveries(nid)
        assert len(messages)==2 and len({m['ID'] for m in messages})==2
        for msg in messages:
            assert msg['MessageID']==nid+'@campus.example'
            body=mailbox('message/'+msg['ID'])
            assert [u['Address'] for u in body['To']]==['g1student@example.test'] and e in body['Text']
            assert not body.get('Cc') and not body.get('Bcc')
            print('same Message-ID',nid,'eventId',e,msg['Created'],flush=True)
        still_cancelled(e)
        passed('MAIL-07')
    finally:revoke(ids)

if __name__=='__main__':
    tests={f.__name__:f for f in (duplicate,schema,outage,disabled,crash)}
    for name in sys.argv[1:] or tests: tests[name]()
