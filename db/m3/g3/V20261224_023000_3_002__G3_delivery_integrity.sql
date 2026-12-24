-- Accepted event identity and its destination survive retries and process restarts.
CREATE TRIGGER g3_event_append_only BEFORE UPDATE OR DELETE ON g3_event
    FOR EACH ROW EXECUTE FUNCTION g3_reject_history_mutation();

CREATE FUNCTION g3_preserve_outbox_identity() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.event_id, NEW.destination) IS DISTINCT FROM (OLD.id, OLD.event_id, OLD.destination) THEN
        RAISE EXCEPTION 'An accepted G3 event cannot be retargeted';
    END IF;
    IF OLD.status = 'DELIVERED' AND NEW IS DISTINCT FROM OLD THEN
        RAISE EXCEPTION 'A delivered G3 event is terminal';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g3_outbox_identity_immutable BEFORE UPDATE ON g3_outbox
    FOR EACH ROW EXECUTE FUNCTION g3_preserve_outbox_identity();

CREATE INDEX g3_operation_expired_lease ON g3_operation(lease_until,id) WHERE status='RUNNING';
CREATE INDEX g3_outbox_expired_lease ON g3_outbox(lease_until,id) WHERE status='RUNNING';
