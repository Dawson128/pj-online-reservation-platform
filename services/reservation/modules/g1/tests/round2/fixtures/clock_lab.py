"""Set a test-only business clock for m1 connections on disposable Compose networks."""
from lab import *

def at(when,moving=False):
    sql(f"update m1.lab_clock set t='{when.isoformat()}', tick=pg_catalog.clock_timestamp(), moving={str(moving).lower()}")
    print('clock',when.isoformat(),moving,flush=True)

def clock():
    assert sql("select count(*) from m1.room where code in ('TEST-1','TEST-2')")=='2'
    sql("""create table if not exists m1.lab_clock(t timestamptz,tick timestamptz,moving boolean);
    truncate m1.lab_clock;
    insert into m1.lab_clock values(now(),now(),true);
    grant select on m1.lab_clock to app_m1;
    create or replace function m1.clock_timestamp() returns timestamptz language sql volatile as $$
      select t + case when moving then pg_catalog.clock_timestamp()-tick else interval '0' end from m1.lab_clock $$;
    create or replace function m1.statement_timestamp() returns timestamptz language sql stable as $$
      select t + case when moving then pg_catalog.statement_timestamp()-tick else interval '0' end from m1.lab_clock $$;""")
    path=Path(os.environ['TARGET'])/'test-clock.yaml'
    path.write_text('services:\n  reservation:\n    environment:\n      SPRING_DATASOURCE_URL: "jdbc:postgresql://postgres:5432/campus?currentSchema=m1,pg_catalog"\n')
    os.environ['COMPOSE_FILE']+=':'+str(path)
    compose('up','-d','--no-deps','--wait','reservation')
    ready(1)
