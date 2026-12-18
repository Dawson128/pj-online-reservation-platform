from flow import call,login,params
from datetime import datetime,timedelta,timezone
who=login('review')
today=datetime.now(timezone(timedelta(hours=8))).date()
dates=dict(startDate=str(today-timedelta(days=1)),endDate=str(today),pageSize=100)
print('Dates',dates)
for name in ('statistics/rooms','statistics'):
 data=call(params(name,dates),who)
 rows=data['rows'] if name=='statistics' else data
 assert len(rows['items'])>0
 fields=sorted({key for row in rows['items'] for key in row})
 print(name,len(rows['items']),fields)
 if name=='statistics':
    assert {'date','roomId','numeratorSeatMinutes','denominatorSeatMinutes','occupancyRate'}<=set(fields)
    assert not any('open' in key.lower() or 'slice' in key.lower() for key in fields)
print('GAP P15-27 No historical opening intervals in P15 or P17')
