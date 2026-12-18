"""Dedicated disposable environment. Cover the backlog link, privacy, and auth downtime."""
from lab import *
from api_matrix_audit import scoped,g5,http,g6
from api_matrix_operations import synthetic

def refs(user,q):
    ops=login('ops')
    actor=g5('auth/me',user)['userId']
    r,r2=sql("select id from m1.room where code in ('TEST-1','TEST-2') order by code").splitlines()
    who=scoped(ops,r,'operation:read')
    other=scoped(ops,r2,'operation:read')
    op,=synthetic(r,actor,'BLOCKED')
    oid,e,hidden=uid(),uid(),uid()
    sql(f"""insert into m1.g1_outbox(id,event_id,event_type,aggregate_id,aggregate_version,room_id,occurred_at,
        payload,operation_id,attempt_count) select '{oid}','{e}','AuditRecorded',source_id,1,room_id,
        clock_timestamp()-interval '2 days',jsonb_build_object('private','{hidden}'),id,3
        from m1.g1_operation where id='{op}';
        update m1.g1_operation set error_body=jsonb_build_object('code','DEPENDENCY_UNAVAILABLE',
          'message','暂不可用','traceId',gen_random_uuid(),'details',jsonb_build_object('fields','[]'::jsonb,
          'conflicts','[]'::jsonb,'currentVersion',null,'operationId',id,'retryAfterSeconds',null)) where id='{op}'""")
    ref=http('admin/metrics',who)['operations']['oldestPendingRef']
    assert ref['kind']=='OUTBOX' and ref['id']==oid
    url='admin/outbox-references/'+oid+'?module=m1&ownerGroup=G1'
    assert ref['detailUrl']=='/api/m3/'+url
    value=g6(url,who,hidden=[hidden])
    assert set(value)==set('id eventId source roomId ownerGroup destination occurredAt acceptedAt attemptCount nextRetryAt error'.split())
    assert value['id']==oid and value['eventId']==e and value['roomId']==r and value['attemptCount']==3
    assert value['source']==http('operations/'+op,who)['source'] and value['occurredAt']==ref['since']
    assert value['acceptedAt'] is None and value['error']['code']=='DEPENDENCY_UNAVAILABLE'
    passed('L09-01')
    g6(url,other,status=404,code='NOT_FOUND',hidden=[hidden,e])
    passed('L09-02')
    path='/internal/outbox-references/'+oid+'?ownerGroup=G1&actorUserId='+g5('auth/me',who)['userId']
    assert internal(1,path,'G1_SERVICE_G6_TOKEN',expected=403)=='FORBIDDEN'
    passed('L09-03')

def main():
    user=login('student')
    day=(datetime.now(tz)+timedelta(days=2)).replace(hour=9,minute=0,second=0,microsecond=0)
    q=params('rooms',period(day))
    assert http(q,user)['items']
    compose('stop','-t','3','approval')
    try:http(q,user,status=503,code='AUTH_UNAVAILABLE')
    finally:compose('start','approval')
    cid=subprocess.check_output(['docker','compose','ps','-q','approval'],text=True).strip()
    wait(lambda:subprocess.check_output(['docker','inspect','--format','{{.State.Health.Status}}',cid],text=True).strip()=='healthy',70)
    assert http(q,user)['items']
    passed('AUTH-12')
    refs(user,q)
if __name__=='__main__':main()
