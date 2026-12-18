"""Use fresh demo + due records. Read through the real reservation service after each write."""
from lab import *

def race(paths, sessions, payloads, keys, success, conflict):
    barrier=Barrier(2)
    def send(i):
        h={**sessions[i],'Content-Type':'application/json','Idempotency-Key':keys[i]}
        req=request.Request(service(1)+'/api/m1/'+paths[i],data=json.dumps(payloads[i]).encode(),headers=h)
        barrier.wait(timeout=4)
        started=time.time_ns()
        try:reply=request.urlopen(req,timeout=15)
        except error.HTTPError as e:reply=e
        row=json.load(reply)
        print('race',paths[i],started,reply.status,row['traceId'],row.get('code'),flush=True)
        if reply.status==409:assert row['code']==conflict and not row.get('data')
        else:assert reply.status==success and row['data']['id']
        return reply.status,row
    assert sessions[0]!=sessions[1] and keys[0]!=keys[1]
    with ThreadPoolExecutor(2) as executor:results=list(executor.map(send,[0,1]))
    assert sorted(x[0] for x in results)==[success,409]
    w=next(i for i in range(2) if results[i][0]==success)
    return w,results[w][1]

def seed():
    due=Path("infra/test/g1/due.sql").read_text().split('set search_path=m1;')[1]
    sql("begin;set search_path=m1;"+due.replace('TEST-2-10','TEST-1-10').replace(
        'generate_series(1,3)','generate_series(6,16)').replace("in ('g1student','g1other')","='g1other'"))
    wait(lambda:sql("select count(*) from m1.violation v join m1.reservation r on r.id=v.reservation_id where seat_code='TEST-1-10'")=='11')
    return sql("select id from m1.room where code='TEST-1'")

def decision(v,review=True,decision="CORRECT"):
    tag=v['appealId'] if review else v['id']
    path='admin/'+('appeals/'+tag+'/decision' if review else 'violations/'+tag+'/correct')
    body=dict(expectedVersion="1",reason="申诉复查"+decision if review else "历史误记",
              evidence=[dict(kind="RESERVATION",id=v['reservationId'])])
    if review:body['decision']=decision
    return path,body

def detail(v):
    return call('appeals/'+v['appealId'],u)

def submit(v):
    a=call('violations/'+v['id']+'/appeals',u,dict(text='复核'),201)
    v['appealId']=a['id']
    assert a['status']=='PENDING' and a['violation']['status']=='ACTIVE'
    return a

def state(v):
    return sql(f"""select v.status,a.status,(select count(*) from m1.violation_correction where violation_id=v.id),
      (select count(*) from m1.g1_outbox where event_type in ('AppealDecided','ViolationCorrected')
       and payload->'payload'->>'violationId'=v.id::text) from m1.violation v join m1.violation_appeal a
       on a.violation_id=v.id where v.id='{v['id']}'""")

def event(v,body,trace=None):
    row=sql(f"""select event_id,payload from m1.g1_outbox where event_type in ('AppealDecided','ViolationCorrected')
          and payload->'payload'->>'violationId'='{v["id"]}'""")
    e,raw=row.split('|',1)
    data=json.loads(raw)
    p=data['payload']
    kind='AppealDecided' if 'decision' in body else 'ViolationCorrected'
    assert (not trace or data['traceId']==trace) and data['eventType']==kind
    assert p['reservationId']==v['reservationId'] and p['ownerId']==v['ownerId'] and p['reason']==body['reason']
    if 'decision' in body:assert p['decision']==body['decision'] and p['appealId']==v['appealId']
    print(kind,e,'trace',data['traceId'])
    return e

def appeal(v):
    path='violations/'+v['id']+'/appeals'
    body=dict(text='复核')
    keys=[uid(),uid()]
    w,res=race([path,path],[u,login('other')],[body,body],keys,201,'DUPLICATE_APPEAL')
    v['appealId']=res['data']['id']
    assert detail(v)['status']=='PENDING' and state(v)=='ACTIVE|PENDING|0|0'
    passed('P10-05')
    key=keys[w]
    call(path,u,dict(text='补充说明'),409,'IDEMPOTENCY_CONFLICT',key)
    assert detail(v)['text']=='复核' and state(v)=='ACTIVE|PENDING|0|0'
    print('CHECK changed text refused before expiry')
    target,b=decision(v,True,'KEEP')
    keep=call(target,m,b)
    assert keep['status']=='KEPT' and state(v)=='ACTIVE|KEPT|0|1'
    e=event(v,b)
    passed('E04-01')
    sql(f"update m1.g1_idempotency set created_at=created_at-interval '25 hours',expires_at=expires_at-interval '25 hours' where idem_key='{key}'")
    assert sql(f"select count(*) from m1.g1_idempotency where idem_key='{key}' and expires_at<now()")=='1'
    replay=call(path,u,body,200,key=key,replay=True)
    assert replay['id']==v['appealId'] and replay['status']=='KEPT' and state(v)=='ACTIVE|KEPT|0|1'
    passed('P10-06')
    mail(e,addr,['保留违约记录'])

def compete(v,cross):
    submit(v)
    paths,bodies=zip(decision(v),decision(v,not cross,'KEEP'))
    sessions=[m,login('review')]
    w,res=race(paths,sessions,bodies,[uid(),uid()],200,'STATE_CONFLICT')
    b=bodies[w]
    a=detail(v)
    correct=b.get('decision')!='KEEP'
    assert res['data']['status']==a['status']==('CORRECTED' if correct else 'KEPT')
    assert a['decisionReason']==b['reason'] and a['evidence']==b['evidence']
    verify(v,a,b,correct)
    event(v,b,res['traceId'])
    passed('P14-27' if cross else 'P13-03')

def verify(v,a,b,correct=True):
    assert state(v)==('CORRECTED|CORRECTED|1|1' if correct else 'ACTIVE|KEPT|0|1')
    y=next(i for i in call('violations?pageSize=100',u)['items'] if i['id']==v['id'])
    assert y==a['violation'] and y['occurredAt']==v['occurredAt']
    if correct:
        c=y['correction']
        assert c['actorId']==a['reviewerId'] and c['evidence']==a['evidence']==b['evidence']
        assert c['reason']==a['decisionReason']==b['reason']

def rollback(v):
    before=submit(v)
    path,b=decision(v,False)
    key=uid()
    sql(f"""alter table m1.g1_outbox add constraint lab_fail check
          (event_type<>'ViolationCorrected' or payload->'payload'->>'violationId'<>'{v["id"]}') not valid""")
    try:
        call(path,m,b,(500,503),key=key)
        assert state(v)=='ACTIVE|PENDING|0|0' and detail(v)==before
    finally:sql('alter table m1.g1_outbox drop constraint lab_fail')
    result=call(path,m,b,key=key)
    call(path,m,dict(b,evidence=b['evidence']*2),409,'IDEMPOTENCY_CONFLICT',key)
    assert call(path,m,b,key=key)==result
    print('CHECK P14 duplicate evidence conflicts on same key')
    a=detail(v)
    assert a['violation']==result
    verify(v,a,b)
    e=event(v,b)
    passed('P14-26','P14-01','E05-01')
    mail(e,addr,['请查阅最新违约记录'])
    passed('E05-02')

def linked(v,review,mode="limit"):
    before=submit(v)
    path,b=decision(v,review,'KEEP' if review else 'CORRECT')
    # Synthetic historical REPAIR source at the G4 boundary. No G3 service is assumed.
    source=uid()
    sql(f"""insert into m1.resource_claim(id,version,room_id,seat_id,source_type,source_id,start_at,end_at,
    state,effective_at,released_at,reason,source_version,operation_id)
    select gen_random_uuid(),2,room_id,null,case when j=0 then 'REPAIR' else 'ADMIN' end,
    case when j=0 then '{source}'::uuid else gen_random_uuid() end,start_at,end_at,'RELEASED',
    start_at,end_at,'历史复核',2,gen_random_uuid() from m1.reservation cross join generate_series(0,17) j
    where id='{v['reservationId']}'""")
    # Terminal claims require a historical activation. A release-only tombstone has none.
    sql(f"""insert into m1.claim_history(id,claim_id,event_id,state,effective_at,processed_at,
        reason,operation_id,source_version)
        select gen_random_uuid(),c.id,gen_random_uuid(),e.state,e.at,e.at,'复核',c.operation_id,e.version
        from m1.resource_claim c cross join lateral (values
            ('ACTIVE',c.effective_at,1),('RELEASED',c.released_at,2)) e(state,at,version)
        where c.source_id='{source}'""")
    claims=sql(f"""select c.id from m1.resource_claim c join m1.reservation r on c.room_id=r.room_id
         and c.start_at=r.start_at and c.end_at=r.end_at where c.source_type in ('ADMIN','PERSONAL')
         and r.id='{v['reservationId']}' order by c.id""").splitlines()
    audit=wait(lambda:sql(f"""select event_id from m1.g1_outbox where aggregate_id='{v['reservationId']}'
          and event_type='ReservationCancelled' and delivered_at is not null"""))
    refs=[dict(kind='RESERVATION',id=v['reservationId']),dict(kind='AUDIT',id=audit)]+[dict(kind='CLAIM',id=x) for x in claims]
    assert len(refs)==20
    if mode in ("claim","tombstone"):
        claim=sql(f"select id from m1.resource_claim where source_type='REPAIR' and source_id='{source}'")
        assert str(UUID(claim))==claim and source!=claim
        if mode=='tombstone':
            sql(f"""delete from m1.claim_history where claim_id='{claim}' and state='ACTIVE';
                update m1.resource_claim set released_at=effective_at,version=1,end_at=null where id='{claim}';
                update m1.claim_history set effective_at=(select effective_at from m1.resource_claim where id='{claim}'),
                  processed_at=(select effective_at from m1.resource_claim where id='{claim}') where claim_id='{claim}'""")
        b['evidence']=[dict(kind='CLAIM',id=claim)]
        ids=grant('OPERATIONS_ADMIN',room,['audit:read'])
        try:
            obj=call(path,login('review'),b)
            a=detail(v)
            verify(v,a,b)
            assert obj==a['violation']
            if mode=='tombstone':
                assert obj['correction'].get('source') is None
                print('CHECK release-only claim never activated, no correction source')
                return
            assert obj['correction']['source']==dict(type='REPAIR',id=source)
            passed('P14-03')
        finally:revoke(ids)
        return
    if mode=="workorder":
        refs=[dict(kind='WORK_ORDER',id=source)]
        # A school-wide workorder:read grant exists by default. Restrict it for the negative control.
        sql("""create table m2.lab_access as with removed as (delete from m2.role_grant where role_id=
            (select id from m2.role where key='OPERATIONS_ADMIN') and action='workorder:read' returning *) select * from removed""")
        try:call(path,login('review'),dict(b,evidence=refs[:1]),403,'FORBIDDEN')
        finally:sql('insert into m2.role_grant select * from m2.lab_access;drop table m2.lab_access')
        assert detail(v)==before and state(v)=='ACTIVE|PENDING|0|0'
        print('PARTIAL denied synthetic work order',review)
    ids=grant('OPERATIONS_ADMIN',room,['audit:read'])
    try:
        b.update(evidence=refs)
        obj=call(path,login('review'),b)
        a=detail(v)
        assert a['evidence']==refs
        verify(v,a,b,not review)
        if mode=='workorder':
            if not review:assert obj['correction']['source']==dict(type='REPAIR',id=source)
            print('PARTIAL accepted synthetic work order',review)
            return
        if review:
            assert obj['status']==a['status']=='KEPT'
            passed('P13-22','P13-24','P13-26')
        else:
            assert obj['status']=='CORRECTED'
            passed('P14-21','P14-23','P14-25')
    finally:revoke(ids)

def correct(v):
    submit(v)
    path,b=decision(v)
    key=uid()
    result=call(path,m,b,key=key)
    call(path,m,dict(b,evidence=b['evidence']*2),409,'IDEMPOTENCY_CONFLICT',key)
    assert call(path,m,b,key=key)==result
    print('CHECK P13 duplicate evidence conflicts on same key')
    assert result['status']=='CORRECTED'
    verify(v,detail(v),b)
    e=event(v,b)
    passed('P13-02','E04-02')
    mail(e,addr,['违约记录已冲正'])
    passed('E04-03')

if __name__=='__main__':
    room=seed()
    u,m=login('other'),login('review')
    addr='g1other@example.test'
    rows=[v for v in call('violations?status=ACTIVE&pageSize=100',u)['items'] if not v['appealId'] and v['roomId']==room]
    assert len(rows)==11
    appeal(rows[0])
    compete(rows[1],True)
    compete(rows[2],False)
    correct(rows[3])
    rollback(rows[4])
    linked(rows[5],True)
    linked(rows[6],False)
    linked(rows[7],False,'claim')
    linked(rows[8],False,'tombstone')
    linked(rows[9],False,'workorder')
    linked(rows[10],True,'workorder')
