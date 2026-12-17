-- Only for an isolated Compose fixture without concurrent writers.
-- Hash committed business facts. Async delivery fields and rejected-request audits can change.
\set ON_ERROR_STOP on
begin isolation level repeatable read read only;
set local search_path=m1;
select 1 / (exists(select from room where code='TEST-1'))::int;
select md5(string_agg(fact,',' order by fact)) from (
 select 'reservation'||to_jsonb(r)::text fact from reservation r
 union all select 'history'||to_jsonb(r)::text from reservation_history r
 union all select 'failures'||to_jsonb(r)::text from g1_code_failure r
 union all select 'intent'||to_jsonb(r)::text from g1_creation_intent r
 union all select 'claim'||to_jsonb(r)::text from resource_claim r
 union all select 'sourceHistory'||to_jsonb(r)::text from claim_history r
 union all select 'violation'||to_jsonb(r)::text from violation r
 union all select 'appeal'||to_jsonb(r)::text from violation_appeal r
 union all select 'correction'||to_jsonb(r)::text from violation_correction r
 union all select 'success'||payload::text from g1_outbox
 where payload#>>'{audit,result}' is distinct from 'FAILURE'
 union all select 'fixture'
) facts;
commit;
