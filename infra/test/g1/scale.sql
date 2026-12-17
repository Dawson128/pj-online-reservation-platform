-- Dedicated disposable cluster only, after the base flow and browser cases.
\set ON_ERROR_STOP on
begin;
select 1 / (:'g1_demo'='1')::int;
do $$ begin
 if (select count(*) from m1.room) <> 2 or
    (select count(*) from m1.room where code in ('TEST-1','TEST-2')) <> 2 or
    not exists(select from m2.account where user_code='g1other') then
  raise exception 'Expected the isolated G1 fixture';
 end if;
end $$;
insert into m2.account(id,user_code,display_name,department_id,email,password_hash,must_change_password)
select gen_random_uuid(),'g1race'||i,'race'||i,a.department_id,'race'||i||'@example.test',a.password_hash,false
from m2.account a cross join generate_series(1,20) i where a.user_code='g1student';
insert into m2.role_binding(id,account_id,role_id)
select gen_random_uuid(),a.id,r.id from m2.account a join m2.role r on r.key='STUDENT'
where a.user_code ~ '^g1race[0-9]+$';
set search_path=m1;
insert into room(id,version,code,name,location,area,room_type,capacity,school_wide,enabled,created_at)
select gen_random_uuid(),1,'PAGE-'||i,'分页室'||i,'南楼','南区','CLASSROOM',3,true,true,now()-interval '10 days' from generate_series(1,101) i;
insert into opening_rule select gen_random_uuid(),id,1,now()-interval '10 days' from room where code like 'PAGE-%';
insert into opening_weekly select gen_random_uuid(),o.id,i,1,0,1440 from opening_rule o join room r on r.id=o.room_id
cross join generate_series(1,7)i where r.code like 'PAGE-%';
insert into seat(id,version,room_id,code,socket_type,enabled,created_at)
select gen_random_uuid(),1,id,code||'-'||suffix,kind,true,now()-interval '10 days' from room
cross join (values ('A12','FIXED'),('B12','RAIL'),('C12','NONE')) types(suffix,kind)
where code like 'PAGE-%';
commit;
