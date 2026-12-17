"""Consumer-side P03-06 control only. Do not count as a real G2 application."""
from lab import *
start=(datetime.now(tz)+timedelta(days=1)).replace(hour=11,minute=0,second=0,microsecond=0)
room=sql("select id from m1.room where code='TEST-1'")
UUID(room)
key=uid()
sql(f"""create table m2.lab_pending(id uuid primary key, room_id uuid, status text, start_at timestamptz, end_at timestamptz);
insert into m2.lab_pending values ('{key}','{room}','PENDING','{start.isoformat()}','{(start+timedelta(hours=1)).isoformat()}')""")
def check():
    return sql(f"""select count(*) from m2.lab_pending p where p.id='{key}' and p.status='PENDING'
        and not exists(select from m1.resource_claim c where c.room_id=p.room_id and c.state='ACTIVE'
          and c.source_type='WHOLE' and c.start_at<p.end_at and c.end_at>p.start_at)""")
assert check()=='1'
user=login('student')
r=post(user,start,'TEST-1-8')
assert r['roomId']==room and r['status']=='RESERVED' and check()=='1'
assert sql(f"select state from m1.resource_claim where source_id='{r['id']}' and source_type='PERSONAL'")=='ACTIVE'
print('PARTIAL P03-06 synthetic pending record, HTTP 201, personal only',r['id'])
cancel(user,r)
sql('drop table m2.lab_pending')
