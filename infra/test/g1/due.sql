\set ON_ERROR_STOP on
-- Only run on a disposable, dedicated PostgreSQL cluster, using -v g1_demo=1.
\if :{?g1_demo}
\else
  \echo 'Missing explicit g1_demo variable, refusing fixture'
  \quit
\endif
begin;
select 1 / (:'g1_demo'='1')::int;
do $$ begin
 if (select count(*) from m2.account where user_code like 'g1%')<>5 or exists (select from m1.violation)
   or exists (select from m1.reservation) then raise exception 'Run immediately after demo.sql'; end if;
end $$;
set search_path=m1;
with rec as (
 insert into reservation(id,owner_id,department_snapshot,room_id,room_code,room_name,seat_id,seat_code,start_at,end_at,checkin_deadline,status,config_version,max_hours,advance_days,created_at)
 select gen_random_uuid(),a.id,a.department_id,r.id,r.code,r.name,s.id,s.code,t,t+interval '1 hour',t+interval '15 minutes','RESERVED',1,4,7,t-interval '1 hour'
 from m2.account a join seat s on s.code=(case when a.user_code='g1other' then 'TEST-2-10' else 'TEST-2-11' end) join room r on r.id=s.room_id cross join lateral
 (select date_trunc('hour',now()) - j*interval '1 hour' t from generate_series(1,3) j) f
 where a.user_code in ('g1student','g1other') and (a.user_code='g1other' or t>=date_trunc('hour',now())-interval '2 hours')
 returning *
)
insert into resource_claim(id,version,room_id,seat_id,source_type,source_id,start_at,end_at,state,effective_at,reason,source_version,operation_id)
select gen_random_uuid(),1,room_id,seat_id,'PERSONAL',id,start_at,end_at,'ACTIVE',created_at,'测试',1,gen_random_uuid() from rec;
commit;
