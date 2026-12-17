-- One connected, synthetic fixture per G1 table. Only used by test-retention.sh.
SET search_path = m1, pg_catalog;
SELECT gen_random_uuid() AS r, gen_random_uuid() AS v, gen_random_uuid() AS u,
       gen_random_uuid() AS room, gen_random_uuid() AS op, gen_random_uuid() AS e
\gset
INSERT INTO reservation(id,owner_id,department_snapshot,room_id,room_code,room_name,seat_id,
    seat_code,start_at,end_at,checkin_deadline,status,cancelled_at,cancel_reason,violation_id,
    config_version,max_hours,advance_days)
VALUES (:'r',:'u',gen_random_uuid(),:'room','TEST','TEST',gen_random_uuid(),'S',
    now(),now()+interval '1 hour',now()+interval '15 minutes','CANCELLED_NO_SHOW',now(),'test',:'v',1,1,1);
INSERT INTO reservation_history(id,reservation_id,version,actor_id,actor_kind,action,to_status,
    effective_at,processed_at,trace_id)
VALUES (gen_random_uuid(),:'r',1,:'u','USER','TEST','RESERVED',now(),now(),gen_random_uuid());
INSERT INTO violation(id,reservation_id,owner_id,room_id,occurred_at,processed_at,reason,status)
VALUES (:'v',:'r',:'u',:'room',now(),now(),'test','CORRECTED');
INSERT INTO violation_appeal(id,violation_id,text,status) VALUES (gen_random_uuid(),:'v','test','CORRECTED');
INSERT INTO violation_correction(id,violation_id,actor_id,reason,evidence)
VALUES (gen_random_uuid(),:'v',:'u','test','[{}]');
INSERT INTO room_code(id,room_id,local_date,code_hash,encrypted_code)
VALUES (gen_random_uuid(),:'room',current_date,repeat('a',64),'test');
INSERT INTO g1_code_failure(id,room_id,owner_id) VALUES (gen_random_uuid(),:'room',:'u');
INSERT INTO g1_reminder VALUES (:'r','EARLY',now(),now());
INSERT INTO g1_creation_intent(id,actor_id,method,canonical_path,idem_key,request_digest,object_id)
VALUES (gen_random_uuid(),:'u','POST','/test',gen_random_uuid(),repeat('b',64),:'r');
INSERT INTO g1_idempotency(id,actor_id,method,canonical_path,idem_key,request_digest,response_status,response_body,expires_at)
VALUES (gen_random_uuid(),:'u','POST','/test',gen_random_uuid(),repeat('c',64),201,'{}',now());
INSERT INTO g1_operation(id,source_type,source_id,scope_kind,category,event_id,operation_id,request_digest,status_url)
VALUES (gen_random_uuid(),'PERSONAL',:'r','ROOM','OTHER',:'e',:'op',repeat('d',64),'/test');
INSERT INTO g1_operation_retry(id,operation_id,actor_id,trace_id,reason)
VALUES (gen_random_uuid(),:'op',:'u',gen_random_uuid(),'test');
INSERT INTO g1_outbox(id,event_id,event_type,aggregate_id,aggregate_version,occurred_at,payload,operation_id)
VALUES (gen_random_uuid(),:'e','TEST',:'r',1,now(),'{}',:'op');
INSERT INTO g1_inbox(event_id,producer,event_type,schema_version) VALUES (:'e','G6','TEST',1);
