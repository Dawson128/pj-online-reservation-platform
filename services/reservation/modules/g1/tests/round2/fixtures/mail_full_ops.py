"""Real G6 outage, G1 pre-transfer restart and 300-second monitoring on a dedicated stack."""
from mail_full_retry import *

def snapshot(e):
    UUID(e)
    return json.loads(sql(f"""select json_build_array(o.delivered_at is not null,p.status,p.attempt_count,
        (select count(*) from m3.g6_inbox where event_id=o.event_id),
        (select count(*) from m3.g6_operation where event_id=o.event_id),
        (select count(*) from m3.g6_audit_event where id=o.event_id),
        (select id from m3.g6_notification where event_id=o.event_id),
        (select status from m3.g6_notification where event_id=o.event_id))
        from m1.g1_outbox o join m1.g1_operation p using(operation_id) where o.event_id='{e}'"""))

def monitor(on_settled=None):
    from mail_full_faults import trigger
    student=login('student')
    assert mailbox('messages?limit=1')['total']<400
    compose('stop','maintenance')
    try:
        backlog=make_cancel(student,15)
        wait(lambda:snapshot(backlog)[1]=='RETRY_WAIT',45,'queue blocked before transfer')
        # MAIL-14 has its own event. The dispatcher cannot claim it until after the service has stopped.
        with trigger('m1.g1_outbox','after insert',"""
            if new.event_type='ReservationCancelled' then
                update m1.g1_operation set next_retry_at=now()+interval '35 seconds' where operation_id=new.operation_id;
            end if;"""):
            delayed=make_cancel(student,14)
        events=[backlog,delayed]
        before={e:original(e) for e in events}
        compose('stop','reservation')
        for e in events:
            frozen=snapshot(e)
            print('stopped before transfer',e,frozen,flush=True)
            assert not frozen[0] and frozen[3:6]==[0,0,0]
            if e==delayed:assert frozen[1:3]==['PENDING',0]
    finally:
        compose('start','reservation')
        ready(1)
        resumed=time.monotonic()
        compose('start','maintenance')
        ready(3)
    assert {e:original(e) for e in events}==before
    recovery=time.monotonic()
    accepted=set()
    for second in range(301):
        time.sleep(max(0,recovery+second-time.monotonic()))
        elapsed=time.monotonic()-recovery
        for e in events:
            state=snapshot(e)
            received=deliveries(state[6]) if state[6] else []
            assert len(received)<=1 and max(state[3:6])<=1
            print('OPS',second,round(elapsed,2),e,*state,'mail',len(received),flush=True)
            if state[0] and state[7]=='SENT' and len(received)==1 and e not in accepted:
                now=time.monotonic()
                assert now-resumed<=300 and now-recovery<=300
                assert state[1]=='SUCCEEDED' and state[3:6]==[1,1,1]
                created=mail(e,'g1student@example.test',[before[e]['aggregate']['id']])
                print('received',e,created.isoformat(),round(now-resumed,2),flush=True)
                accepted.add(e)
            if e in accepted:assert state[0] and state[7]=='SENT' and len(received)==1
        if len(accepted)==2 and on_settled:
            on_settled()
            on_settled=None
    assert len(accepted)==2 and {e:original(e) for e in events}==before
    for e in events:
        still_cancelled(e)
        assert facts([e])[e]['attempts']==['ACCEPTED']
    passed('MAIL-14','OPS-01')

def main():
    if 'faults' not in sys.argv[1:]:
        monitor()
        return
    # Both operational events must be delivered and verified first. Continue read-only observation by ID.
    jobs=[]
    with ThreadPoolExecutor(max_workers=1) as worker:
        def start_others():
            jobs.append(worker.submit(subprocess.run,[sys.executable,'-B',str(Path(__file__).with_name('mail_full_faults.py'))],check=True,timeout=600))
        monitor(start_others)
        jobs[0].result()

if __name__=='__main__':main()
