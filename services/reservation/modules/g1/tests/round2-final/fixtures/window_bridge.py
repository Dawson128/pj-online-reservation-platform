"""Small private subprocess bridge: clock and read-only per-reservation evidence.
Input/output are never logged by the runner. Only UUIDs and clock values accepted.
"""
from clock_lab import at, sql, tz
from datetime import datetime
from uuid import UUID
from contextlib import redirect_stdout
import io
import json
import sys

data = json.load(sys.stdin)
if data['action'] == 'clock':
    with redirect_stdout(io.StringIO()):
        at(datetime.fromtimestamp(data['time']/1000, tz), moving=data.get('moving', False))
    print('{}')
elif data['action'] == 'facts':
    rid = str(UUID(data['id']))
    # Success payloads only: delivery retries and refusal audit rows are excluded.
    print(sql(f"""select json_build_object(
      'status',r.status,'checkedInAt',r.checked_in_at,'version',r.version::text,
      'history',(select count(*) from m1.reservation_history where reservation_id=r.id),
      'checkins',(select count(*) from m1.reservation_history where reservation_id=r.id and to_status='CHECKED_IN'),
      'success',(select count(*) from m1.g1_outbox where aggregate_id=r.id and event_type not like '%Reminder%' and payload#>>'{{audit,result}}' is distinct from 'FAILURE'),
      'claim',(select md5(string_agg(to_jsonb(c)::text,',' order by c.id)) from m1.resource_claim c where c.source_type='PERSONAL' and c.source_id=r.id),
      'claimHistory',(select count(*) from m1.claim_history h join m1.resource_claim c on c.id=h.claim_id where c.source_type='PERSONAL' and c.source_id=r.id),
      'violations',(select count(*) from m1.violation where reservation_id=r.id))
      from m1.reservation r where id='{rid}'"""))
else:
    raise ValueError('Unknown bridge action')
