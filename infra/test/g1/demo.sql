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
 if exists (select from m1.room) or exists (select from m2.account where user_code <> 'admin')
   or not exists (select from m2.account where user_code='admin') then
   raise exception 'Requires a fresh bootstrapped demo database';
 end if;
end $$;
insert into m2.account(id,user_code,display_name,department_id,email,password_hash,must_change_password)
select gen_random_uuid(),x.code,x.code,a.department_id,x.code||'@example.test',a.password_hash,false from m2.account a
cross join (values ('g1student'),('g1other'),('g1review'),('g1room'),('g1ops')) x(code) where a.user_code='admin' on conflict do nothing;
insert into m2.role_binding(id,account_id,role_id)
select gen_random_uuid(),a.id,r.id from m2.account a join m2.role r on
r.key=case a.user_code when 'g1student' then 'STUDENT' when 'g1other' then 'STUDENT' when 'g1room' then 'ROOM_ADMIN'
when 'g1review' then 'OPERATIONS_ADMIN' when 'g1ops' then 'SYSTEM_ADMIN' end on conflict do nothing;
set search_path=m1;
insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled,created_at)
select gen_random_uuid(),1,'TEST-'||i,'自习室'||i,'教学楼','东区','CLASSROOM',20,true,true,now()-interval '10 days' from generate_series(1,2) i on conflict do nothing;
insert into opening_rule select gen_random_uuid(),id,1,now()-interval '10 days' from room on conflict do nothing;
insert into opening_weekly select gen_random_uuid(),id,i,1,0,1440 from opening_rule cross join generate_series(1,7)i on conflict do nothing;
insert into seat(id,version,room_id,code,socket_type,enabled,created_at)
select gen_random_uuid(),1,id,code||'-'||i,'FIXED',true,now()-interval '10 days' from room cross join generate_series(1,20)i on conflict do nothing;
commit;
