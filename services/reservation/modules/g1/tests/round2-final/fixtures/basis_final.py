"""H01-H12 real-service/browser reads of explicitly synthetic historical fixtures.

Disposable demo+due stack only. SQL constructs historical facts; this does not claim
to exercise the business write paths, which ReservationBasisIT covers separately.
"""
from clock_lab import clock, at, sql, tz, project, compose, ready
from api_matrix import login, g5, account, call, uid
from datetime import datetime, timedelta
from pathlib import Path
import tempfile
import subprocess
import os
import json
import re
from hashlib import sha256

day = (datetime.now(tz)-timedelta(days=2)).replace(hour=9,minute=0,second=0,microsecond=0)
def stamp(hours):
    return (day.replace(hour=0)+timedelta(hours=hours)).isoformat()
def q(value):
    return "'"+str(value).replace("'","''")+"'"

def prepare():
    ops=login('ops')
    owner=call('auth/login',body=dict(account='g1student',password=os.environ['G5_BOOTSTRAP_PASSWORD']))
    identity=g5('auth/me',owner)
    other_identity=g5('auth/me',login('other'))
    def reader(grants):
        tag=uid()[:8].upper()
        role=g5('admin/roles',ops,dict(key='H'+tag,name='合成历史读者'+tag,grants=grants),201)
        name,_=account(ops,[role['id']])
        return 'g1'+name
    full=reader([dict(action=a,scope=dict(kind='SCHOOL')) for a in ('statistics:read','resource:trace')])
    rows=[]
    for n in range(1,13):
        rid=uid(); code='H%02d-'%n+uid()[:8]
        count=2 if n in (5,10,12) else 1
        seats=[uid() for _ in range(count)]
        sql(f"""insert into m1.room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled,created_at)
          values ('{rid}',1,'{code}','合成历史{n}','合成教学楼','历史测试','CLASSROOM',20,true,true,'{stamp(-24)}');""")
        for i,sid in enumerate(seats):
            sql(f"insert into m1.seat(id,version,room_id,code,socket_type,enabled,created_at) values ('{sid}',1,'{rid}','{code}-{i}','FIXED',true,'{stamp(-24)}')")
        def opening(intervals,version=1,when=-24):
            rule=uid()
            sql(f"insert into m1.opening_rule values ('{rule}','{rid}',{version},'{stamp(when)}')")
            for seq,(a,b) in enumerate(intervals,1):
                # The overnight example has exactly one opening on each of two dates.
                days = "generate_series(1,7)d"
                if n==8:
                    weekday=(day+timedelta(days=1 if a==0 else 0)).isoweekday()
                    days=f"generate_series({weekday},{weekday})d"
                sql(f"insert into m1.opening_weekly select gen_random_uuid(),'{rule}',d,{seq},{a*60},{b*60} from {days}")
        intervals={1:[(9,10)],2:[(9,10),(14,16)],3:[],4:[(9,11)],5:[(9,11)],6:[(9,12)],7:[(9,11)],8:[(0,1),(23,24)],9:[(9,10)],10:[(9,10)],11:[(9,10)],12:[(9,11)]}[n]
        opening(intervals)
        if n==1:opening([(9,11)],2,24)
        sources=[]
        def source(kind,a,b,release=None,seat=None,source_id=None,release_reason=None):
            cid=uid(); sid=source_id or uid(); state='RELEASED' if release is not None else 'ACTIVE'
            reason='个人预约' if kind=='PERSONAL' else '合成建立理由'
            release_reason=release_reason or ('到期完成' if kind=='PERSONAL' else '合成解除理由')
            sql(f"""insert into m1.resource_claim(id,version,room_id,seat_id,source_type,source_id,start_at,end_at,state,effective_at,released_at,reason,release_reason,source_version,operation_id,created_at)
              values ('{cid}',{2 if release is not None else 1},'{rid}',{q(seat) if seat else 'null'},'{kind}','{sid}','{stamp(a)}',{q(stamp(b)) if b is not None else 'null'},'{state}','{stamp(a)}',{q(stamp(release)) if release is not None else 'null'},{q(reason)},{q(release_reason) if release is not None else 'null'},{2 if release is not None else 1},'{uid()}','{stamp(a)}');
              insert into m1.claim_history(id,claim_id,event_id,state,effective_at,processed_at,reason,operation_id,source_version)
              values ('{uid()}','{cid}','{uid()}','ACTIVE','{stamp(a)}','{stamp(a)}',{q(reason)},'{uid()}',1);""")
            if release is not None:
                sql(f"insert into m1.claim_history(id,claim_id,event_id,state,effective_at,processed_at,reason,operation_id,source_version) values ('{uid()}','{cid}','{uid()}','RELEASED','{stamp(release)}','{stamp(release)}',{q(release_reason)},'{uid()}',2)")
            sources.append(dict(id=sid,claimId=cid,type=kind,reason=reason,releaseReason=release_reason,fromAt=stamp(a),releasedAt=stamp(release) if release is not None else None))
            return sid
        def personal(a,b,status='COMPLETED',release=None,seat=0):
            res=uid(); cancel=status=='CANCELLED_SYSTEM'; checked=status!='RESERVED'
            who=other_identity if n==12 and seat==1 else identity
            sql(f"""insert into m1.reservation(id,owner_id,department_snapshot,room_id,room_code,room_name,seat_id,seat_code,start_at,end_at,checkin_deadline,status,checked_in_at,cancelled_at,cancel_reason,source_type,source_id,config_version,max_hours,advance_days,version,created_at,updated_at)
              values ('{res}','{who['userId']}','{who['deptId']}','{rid}','{code}','合成历史{n}','{seats[seat]}','{code}-{seat}','{stamp(a)}','{stamp(b)}','{stamp(a+.25)}','{status}',{q(stamp(a)) if checked else 'null'},{q(stamp(release)) if cancel else 'null'},{q('合成私密取消描述') if cancel else 'null'},'PERSONAL','{res}',1,4,7,1,'{stamp(a-1)}','{stamp(a)}')""")
            source('PERSONAL',a,b,release,seats[seat],res,release_reason='系统取消' if cancel else None)
            return res
        if n==4:source('REPAIR',10,None,11)
        if n==5:source('WHOLE',10,11)
        if n==6:source('REPAIR',10,None,11);source('ADMIN',10.5,11.5)
        if n==7:personal(9,10,release=10);source('REPAIR',10,None,11)
        if n==8:personal(23,25,release=25)
        if n==9:personal(9,10,release=10)
        if n==10:personal(9,10,release=10)
        if n==11:personal(9,10,'CANCELLED_SYSTEM',9.5);source('REPAIR',9.5,None,10)
        if n==12:personal(9,11,'CHECKED_IN');personal(10,11,'RESERVED',seat=1)
        used,available={1:(0,60),2:(0,180),3:(0,0),4:(0,60),5:(0,120),6:(0,90),7:(60,60),8:(60,60),9:(60,60),10:(60,120),11:(30,30),12:(30,60)}[n]
        rows.append(dict(n=n,roomId=rid,code=code,seats=seats,sources=sources,date=str(day.date()),asOf=stamp(9.5 if n==12 else 36),used=used,available=available))
    scoped=reader([dict(action='statistics:read',scope=dict(kind='ROOM',roomId=rows[8]['roomId']))])
    return dict(rows=rows,reader=full,scoped=scoped)

def main():
    assert int(project[8:])>=194
    assert re.fullmatch(r'https://127\.0\.0\.1:\d+',os.environ['G1_E2E_ORIGIN'])
    assert int(os.environ['G1_E2E_ORIGIN'].rsplit(':',1)[1])==int(os.environ['G1_TEST_M1_PORT'])-8
    clock()
    old_compose=os.environ['COMPOSE_FILE']
    override=Path(os.environ['TARGET'])/'basis-jobs.yaml'
    override.write_text('services:\n  reservation:\n    environment:\n      G1_JOBS_ENABLED: "false"\n')
    os.environ['COMPOSE_FILE']+=':'+str(override)
    compose('up','-d','--no-deps','--wait','reservation');ready(1)
    assert sql("select count(*) from pg_proc p join pg_namespace n on n.oid=p.pronamespace where n.nspname='m1' and p.proname='transaction_timestamp'")=='0'
    try:
        for name in ('basis_final.py','basis_final.cjs'):
            file=Path(__file__).with_name(name)
            print(name,sha256(file.read_bytes()).hexdigest(),flush=True)
        sql('create function m1.transaction_timestamp() returns timestamptz language sql stable as $$select m1.statement_timestamp()$$')
        metadata=prepare()
        print('CHECK H synthetic persistence fixtures; real HTTP/UI reads and traces',flush=True)
        with tempfile.NamedTemporaryFile(mode='w',suffix='.json') as f:
            json.dump(metadata,f);f.flush()
            subprocess.run(['node',str(Path(__file__).with_suffix('.cjs')),f.name],check=True,timeout=600)
    finally:
        sql('drop function if exists m1.transaction_timestamp()')
        at(datetime.now(tz),moving=True)
        os.environ['COMPOSE_FILE']=old_compose
        compose('up','-d','--no-deps','--wait','reservation');ready(1)
        print('CHECK H business clock restored',flush=True)

if __name__=='__main__':main()
