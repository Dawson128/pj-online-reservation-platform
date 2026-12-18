"""Helpers for synthetic g1verifyN Compose stacks. Never point at a shared database."""
from flow import *
import time,sys
from uuid import UUID

project=os.environ["COMPOSE_PROJECT_NAME"]
assert re.fullmatch(r'g1verify[1-9][0-9]*',project) and __debug__
assert all(int(os.environ[k])==28000+int(project[8:])*100+n for k,n in
           [('G1_TEST_M1_PORT',81),('G1_TEST_M2_PORT',82),('M3_PORT',83),('MAIL_PORT',25)])
tz=timezone(timedelta(hours=8))
def compose(*args):
    subprocess.run(['docker','compose',*args],check=True,timeout=150,stdout=subprocess.DEVNULL)

def sql(q):
    return subprocess.check_output(['docker','compose','exec','-T','postgres','psql','-XqAt',
        '-v','ON_ERROR_STOP=1','-U','postgres','-d','campus'],input=q,text=True,timeout=25).strip()

def wait(fn,seconds=45,why="condition",delay=1):
    start=time.monotonic()
    while True:
        result=fn()
        if result:return result
        if time.monotonic()-start>seconds:raise AssertionError('timeout '+why)
        time.sleep(delay)

def service(s):
    port=os.environ['M3_PORT' if s==3 else f'G1_TEST_M{s}_PORT']
    return 'http://127.0.0.1:'+port

def api(s,path,headers,body=None,expected=200,verb=None):
    h=dict(headers)
    if body is not None:
        h.update({'Content-Type':'application/json','Idempotency-Key':uid()})
    req=request.Request(service(s)+path,headers=h,method=verb,data=None if body is None else json.dumps(body).encode())
    try:r=request.urlopen(req,timeout=25)
    except error.HTTPError as e:r=e
    raw=r.read()
    res=json.loads(raw) if raw else {}
    assert r.status in (expected if isinstance(expected,tuple) else (expected,)),(path.split('?')[0],r.status,res.get("code"))
    return res.get('data') if r.status<400 else res.get('code')

def internal(s,path,key,body=None,expected=200):
    return api(s,path,{'Authorization':'Bearer '+os.environ[key]},body,expected)

def mailbox(path):
    return json.load(request.urlopen('http://127.0.0.1:'+os.environ['MAIL_PORT']+'/api/v1/'+path,timeout=5))

def mail(event,addr,words=()):
    def find():
        hits=[m for m in mailbox('messages?limit=500')['messages'] if m['MessageID'].split('@')[0]==nid]
        if not hits:return None
        assert len(hits)==1
        m=mailbox('message/'+hits[0]['ID'])
        assert [u['Address'] for u in m['To']]==[addr] and not m.get('Cc') and not m.get('Bcc')
        assert event in m['Text'] and all(v in m['Text'] for v in words)
        return datetime.fromisoformat(re.sub(r'\.(\d+)',lambda m:'.'+m[1][:6].ljust(6,'0'),hits[0]['Created'].replace('Z','+00:00')))
    UUID(event)
    nid=wait(lambda:sql(f"select id from m3.g6_notification where event_id='{event}' and status='SENT'"),55,'notification')
    UUID(nid)
    assert sql(f"select count(*) from m3.g6_notification where event_id='{event}'")=='1'
    return wait(find,5,'mailbox')

def post(user,start,seat,hours=1):
    sid=sql(f"select id from m1.seat where code='{seat}'")
    UUID(sid)
    return call('reservations',user,dict(seatId=sid,**period(start,hours)),201)

def event_for(row,kind):
    return sql(f"select event_id from m1.g1_outbox where aggregate_id='{row['id']}' and event_type='{kind}'")

def grant(role,room,actions):
    UUID(room)
    ids=[]
    for action in actions:
        id=uid()
        sql(f"""insert into m2.role_grant(id,role_id,action,scope_kind,room_id)
            select '{id}',id,'{action}','ROOM','{room}' from m2.role where key='{role}'""")
        ids.append(id)
    return ids

def revoke(ids):
    for id in ids:
        UUID(id)
        sql(f"delete from m2.role_grant where id='{id}'")

def ready(s):
    def ping():
        try:return request.urlopen(service(s)+'/actuator/health/liveness',timeout=2).status==200
        except Exception:return False
    wait(ping,70,'service '+str(s))
