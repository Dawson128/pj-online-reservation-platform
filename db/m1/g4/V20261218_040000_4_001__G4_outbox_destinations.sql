-- One durable acknowledgment per destination; never treat G6 as a G2 receipt.
ALTER TABLE g4_outbox ADD COLUMN destination varchar(2) NOT NULL DEFAULT 'G6';
ALTER TABLE g4_outbox ADD CONSTRAINT g4_outbox_destination_ck CHECK(destination IN ('G2','G6'));
ALTER TABLE g4_outbox DROP CONSTRAINT g4_outbox_event_uk;
ALTER TABLE g4_outbox ADD CONSTRAINT g4_outbox_event_destination_uk UNIQUE(event_id,destination);
-- Previously acknowledged invalidations still need their independent G2 delivery.
INSERT INTO g4_outbox(id,event_id,event_type,schema_version,producer,aggregate_type,aggregate_id,
  aggregate_version,room_id,occurred_at,actor_id,actor_kind,trace_id,operation_id,payload,
  attempt_count,next_retry_at,delivered_at,destination)
SELECT gen_random_uuid(),event_id,event_type,schema_version,producer,aggregate_type,aggregate_id,
  aggregate_version,room_id,occurred_at,actor_id,actor_kind,trace_id,operation_id,payload,
  0,now(),NULL,'G2' FROM g4_outbox WHERE event_type='ClaimInvalidated' AND destination='G6';
