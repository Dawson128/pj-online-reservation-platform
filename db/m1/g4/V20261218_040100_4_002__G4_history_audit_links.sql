-- Truthful reconciliation of pre-existing ledger history, not a guessed original actor/action.
DO $$
DECLARE h record; event uuid; envelope jsonb; processed text;
BEGIN
  FOR h IN SELECT ch.*,c.source_type,c.source_id,c.room_id
      FROM claim_history ch JOIN resource_claim c ON c.id=ch.claim_id
      WHERE ch.audit_event_id IS NULL LOOP
    event:=gen_random_uuid();
    processed:=to_char(clock_timestamp() AT TIME ZONE 'Asia/Shanghai','YYYY-MM-DD"T"HH24:MI:SS.MS')||'+08:00';
    envelope:=jsonb_build_object('eventId',event,'eventType','AuditRecorded','schemaVersion',1,'producer','G4',
      'aggregate',jsonb_build_object('type',h.source_type,'id',h.source_id),'aggregateVersion',h.source_version::text,
      'roomId',h.room_id,'occurredAt',processed,'actorId',NULL,'actorKind','SYSTEM','traceId',h.event_id,
      'operationId',h.operation_id,'payload','{}'::jsonb,
      'audit',jsonb_build_object('id',event,'producer','G4','source',jsonb_build_object('type',h.source_type,'id',h.source_id),
        'roomId',h.room_id,'scopeKind','ROOM','actorId',NULL,'actorKind','SYSTEM','action','CLAIM_HISTORY_RECONCILE',
        'before','[]'::jsonb,'after',jsonb_build_array(jsonb_build_object('name','claim.state','value',h.state)),
        'reason','Reconciled an existing persisted ledger history; original actor is not inferred.',
        'result','SUCCESS','errorCode',NULL,
        'effectiveAt',to_char(h.effective_at AT TIME ZONE 'Asia/Shanghai','YYYY-MM-DD"T"HH24:MI:SS.MS')||'+08:00',
        'processedAt',processed,'traceId',h.event_id,'operationId',h.operation_id));
    INSERT INTO g4_outbox(id,event_id,event_type,schema_version,producer,aggregate_type,aggregate_id,
      aggregate_version,room_id,occurred_at,actor_id,actor_kind,trace_id,operation_id,payload,attempt_count,next_retry_at,destination)
    VALUES(gen_random_uuid(),event,'AuditRecorded',1,'G4',h.source_type,h.source_id,h.source_version,
      h.room_id,clock_timestamp(),NULL,'SYSTEM',h.event_id,h.operation_id,envelope,0,now(),'G6');
    UPDATE claim_history SET audit_event_id=event WHERE id=h.id;
  END LOOP;
END $$;
