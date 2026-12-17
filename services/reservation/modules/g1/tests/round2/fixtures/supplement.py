"""Recovery, cancellation and reminder negative controls. Use one fresh demo + due stack."""
from eligibility import *
from api_matrix_operations import synthetic,scoped,role,account,g5,http

def retries():
    ops=login('ops')
    r,r2=sql("select id from m1.room where code like 'TEST-%' order by code").splitlines()
    actor=g5('auth/me',login('student'))['userId']
    oid,=synthetic(r,actor,'BLOCKED')
    path='admin/operations/'+oid+'/retry'
    def count():
        return sql(f"select version,status,(select count(*) from m1.g1_operation_retry where operation_id='{oid}') from m1.g1_operation where id='{oid}'")
    body=dict(expectedVersion='1',reason='依赖已恢复')
    http(path,scoped(ops,r,'operation:recover'),body,404,'NOT_FOUND')
    _,split=account(ops,[role(ops,['operation:read'],r),role(ops,['operation:recover'],r2)])
    assert http('operations/'+oid,split)['allowedActions']==[]
    refusal=http(path,split,body,403,'FORBIDDEN')
    from api_matrix_audit import audits
    reader=scoped(ops,r,'audit:read')
    failed,=wait(lambda:audits(reader,traceId=refusal['traceId'])['items'],60)
    assert failed['roomId']==r and failed['scopeKind']=='ROOM' and failed['action']=='G4-P16c'
    assert failed['source']['id']==oid and failed['errorCode']=='FORBIDDEN'
    print('CHECK recovery denial target room', refusal['traceId'])
    assert count()=='1|BLOCKED|0'
    passed('L05-07')
    who=scoped(ops,r,'operation:read','operation:recover')
    stale=http(path,who,dict(body,expectedVersion='2'),409,'VERSION_CONFLICT')
    assert stale['details']['currentVersion']=='1'
    assert count()=='1|BLOCKED|0'
    passed('L05-08')
    key=uid()
    result=http(path,who,body,key=key,replay=False)
    assert result['version']=='2' and result['status']=='PENDING'
    assert result==http(path,who,body,key=key,replay=True)
    http(path,who,dict(body,reason='不同原因'),409,'IDEMPOTENCY_CONFLICT',key=key)
    assert count()=='2|PENDING|1'
    passed('L05-09')

def conflict():
    user=login('other')
    v=next(i for i in call('violations?status=ACTIVE',user)['items'] if not i['appealId'])
    key=uid()
    url='violations/'+v['id']+'/appeals'
    obj=call(url,user,dict(text='复核'),201,key=key)
    sql(f"update m1.g1_idempotency set created_at=created_at-interval '25 hours',expires_at=expires_at-interval '25 hours' where idem_key='{key}'")
    compose('restart','-t','3','reservation')
    ready(1)
    assert sql(f"select count(*) from m1.g1_idempotency where idem_key='{key}' and expires_at<now()")=='1'
    call(url,login('other'),dict(text='补充说明'),409,'IDEMPOTENCY_CONFLICT',key=key)
    assert call('appeals/'+obj['id'],user)==obj and obj['text']=='复核'
    assert sql(f"select count(*) from m1.violation_appeal where violation_id='{v['id']}'")=='1'
    passed('P10-19')

def disable(r,admin):
    rid,sid=r['roomId'],r['seatId']
    ver=sql(f"select version from m1.room where id='{rid}'")
    values=dict(enabled=False)
    change=dict(kind='SEAT_UPDATE',seatId=sid,values=values)
    preview=http('admin/rooms/'+rid+'/impact-preview',admin,dict(expectedVersion=ver,change=change))
    assert preview["affectedCount"]==0
    payload=dict(expectedVersion=sql(f"select version from m1.seat where id='{sid}'"),roomVersion=ver,values=values,impactToken=preview['token'])
    assert not http('admin/seats/'+sid,admin,payload,method='PATCH')['enabled']

def cancels():
    admin=login('room')
    u=login('student')
    day=(datetime.now(tz)+timedelta(days=3)).replace(hour=11,minute=0,second=0,microsecond=0)
    room=sql("select id from m1.room where code='TEST-2'")
    sid=sql("select id from m1.seat where code='TEST-2-7'")
    def seats():
        data=call(params('seats',dict(period(day),roomId=room,pageSize=100)),u)
        assert len(data['items'])==data['total'] and data['items']
        return [i['seat']['id'] for i in data['items']]
    assert sid in seats()
    disable(dict(roomId=room,seatId=sid),admin)
    assert sid not in seats()
    passed('P02-22')
    clock()
    # Reproduce a missed scan in a historical window on a dedicated instance.
    start=datetime.now(tz).replace(hour=9,minute=0,second=0,microsecond=0)-timedelta(days=1)
    sql("""update m1.room set created_at=now()-interval '10 days';
      update m1.seat set created_at=now()-interval '10 days';
      update m1.opening_rule set created_at=now()-interval '10 days'""")
    at(start-timedelta(hours=1))
    u,v,admin=map(login,('student','other','room'))
    a=post(u,start,'TEST-1-1')
    b=post(v,start,'TEST-1-2')
    c=post(u,start+timedelta(hours=1),'TEST-1-3')
    cancel(u,c)
    mail(wait(lambda:event_for(c,'ReservationCancelled')),'g1student@example.test',[c['id'],'你已取消本次预约'])
    sql("""create function m3.hold_late() returns trigger language plpgsql as $$
    begin if (select envelope->>'eventType'='ReservationReminderLate' from m3.g6_inbox where event_id=new.event_id)
    then new.next_retry_at=now()+interval '2 hours';end if;return new;end $$;
    create trigger hold_late before insert on m3.g6_operation for each row execute function m3.hold_late();""")
    at(start+timedelta(minutes=10),True)
    compose('restart','-t','3','reservation')
    ready(1)
    ea,eb=pending(a,late),pending(b,late)
    code=call("rooms/"+a["roomId"]+"/display-code",admin)['code']
    assert call("reservations/"+a["id"]+"/check-in",u,dict(roomCode=code,expectedVersion=a['version']))['status']=='CHECKED_IN'
    suppressed(a,ea,late,'CHECKED_IN')
    source=uid()
    body=dict(operationId=uid(),sourceVersion='1',action='SET_STATE',desiredState='ACTIVE',roomId=b['roomId'],
        actorUserId=None,reason='维修中',traceId=uid(),application=None)
    repair=api(1,'/internal/claims/M3/'+source,{'Authorization':'Bearer '+os.environ['G4_SERVICE_G3_TOKEN']},body,verb='PUT')
    assert repair['state']=='ACTIVE' and repair['impactCount']>=1
    assert call("reservations/"+b["id"],v)['status']=='CANCELLED_SYSTEM'
    suppressed(b,eb,late,'CANCELLED_SYSTEM')
    assert sql(f"select count(*) from m1.violation where reservation_id='{b['id']}'")=='0'
    mail(wait(lambda:event_for(b,'ReservationCancelled')),'g1other@example.test',[b['id'],'系统取消','不计违约','请重新预约'])
    print("CHECK E03-04 USER SYSTEM")
    def release(ver,reason,expected):
        update=dict(body,operationId=uid(),sourceVersion=ver,desiredState='RELEASED',reason=reason,traceId=uid())
        return api(1,'/internal/claims/M3/'+source,{'Authorization':'Bearer '+os.environ['G4_SERVICE_G3_TOKEN']},update,expected,verb='PUT')
    for version,reason in [('9223372036854775808','维修'),('2','😀'*1001),('2','错误\t原因')]:
        assert release(version,reason,400)=='VALIDATION_ERROR'
    released=release('9223372036854775807','  '+'😀'*1000+'  ',200)
    assert released['state']=='RELEASED' and released['reason']=='😀'*1000
    assert released['resultVersion']=='9223372036854775807'
    assert sql(f"select char_length(release_reason) from m1.resource_claim where source_id='{source}' and source_version=9223372036854775807")=='1000'
    print("CHECK repair release max bigint and 1000 code points; overflow and controls rejected")
    time.sleep(61)
    not_sent(ea)
    not_sent(eb)
    passed('I01-05','I01-06')

if __name__=='__main__':
    retries()
    conflict()
    cancels()
