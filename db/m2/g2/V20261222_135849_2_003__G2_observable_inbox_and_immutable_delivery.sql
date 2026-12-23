ALTER TABLE m2.g2_inbox ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK(version>0);
ALTER TABLE m2.g2_inbox ADD COLUMN status varchar(15) NOT NULL DEFAULT 'PENDING'
    CHECK(status IN ('PENDING','RETRY_WAIT','SUCCEEDED','BLOCKED'));
ALTER TABLE m2.g2_inbox ADD COLUMN attempt_count integer NOT NULL DEFAULT 0 CHECK(attempt_count>=0);
ALTER TABLE m2.g2_inbox ADD COLUMN next_retry_at timestamptz;
ALTER TABLE m2.g2_inbox ADD COLUMN updated_at timestamptz NOT NULL DEFAULT clock_timestamp();
ALTER TABLE m2.g2_inbox ADD COLUMN needs_attention boolean NOT NULL DEFAULT false;
ALTER TABLE m2.g2_inbox ADD COLUMN result jsonb;
UPDATE m2.g2_inbox i SET status='SUCCEEDED',updated_at=i.applied_at,
    result=jsonb_build_object('outcome','ALREADY_APPLIED','record',jsonb_build_object('type','WHOLE','id',i.application_id),
      'resultVersion',coalesce((SELECT a.version::text FROM m2.g2_application a WHERE a.id=i.application_id),'1'),
      'effectiveAt',i.envelope->'payload'->'effectiveAt')
    WHERE i.applied_at IS NOT NULL;
ALTER TABLE m2.g2_inbox ADD CONSTRAINT g2_inbox_success_is_applied CHECK((status='SUCCEEDED')=(applied_at IS NOT NULL));
CREATE INDEX g2_inbox_dispatch ON m2.g2_inbox(status,next_retry_at,accepted_at,event_id) WHERE applied_at IS NULL;

CREATE FUNCTION m2.g2_preserve_incoming_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='DELETE' THEN RAISE EXCEPTION 'G2 accepted inbox facts cannot be deleted'; END IF;
    IF (NEW.event_id,NEW.application_id,NEW.room_id,NEW.request_digest,NEW.envelope,NEW.accepted_at)
       IS DISTINCT FROM (OLD.event_id,OLD.application_id,OLD.room_id,OLD.request_digest,OLD.envelope,OLD.accepted_at)
       THEN RAISE EXCEPTION 'An accepted G2 incoming event cannot be retargeted'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g2_inbox_event_immutable BEFORE UPDATE OR DELETE ON m2.g2_inbox
    FOR EACH ROW EXECUTE FUNCTION m2.g2_preserve_incoming_event();
CREATE FUNCTION m2.g2_preserve_delivery_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id,NEW.event_id,NEW.destination) IS DISTINCT FROM (OLD.id,OLD.event_id,OLD.destination)
       THEN RAISE EXCEPTION 'An accepted G2 outgoing delivery cannot be retargeted'; END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g2_delivery_event_immutable BEFORE UPDATE ON m2.g2_outbox
    FOR EACH ROW EXECUTE FUNCTION m2.g2_preserve_delivery_event();
CREATE TRIGGER g2_event_append_only BEFORE UPDATE OR DELETE ON m2.g2_event
    FOR EACH ROW EXECUTE FUNCTION m2.g2_reject_history_mutation();
CREATE TRIGGER g2_recovery_request_append_only BEFORE UPDATE OR DELETE ON m2.g2_recovery_request
    FOR EACH ROW EXECUTE FUNCTION m2.g2_reject_history_mutation();
