-- G2 owns only g2_* objects. External account/room ids have no cross-owner FK.
CREATE TABLE m2.g2_application (
    id uuid PRIMARY KEY,
    version bigint NOT NULL CHECK (version > 0),
    applicant_id uuid NOT NULL,
    room_id uuid NOT NULL,
    start_at timestamptz NOT NULL,
    end_at timestamptz NOT NULL CHECK (end_at > start_at),
    deadline timestamptz NOT NULL,
    status varchar(30) NOT NULL CHECK (status IN ('PENDING_L1','PENDING_L2','ACQUIRING','APPROVED',
        'REJECTED','RESOURCE_CONFLICT','WITHDRAWING','WITHDRAWN','TERMINATING','TERMINATED',
        'EXPIRED','CANCELLED_SYSTEM','FINISHING','FINISHED')),
    phase varchar(20) NOT NULL CHECK (phase IN ('NONE','ACQUIRING','VERIFYING','RELEASING')),
    source_version bigint NOT NULL CHECK (source_version > 0),
    current_operation_id uuid,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL CHECK (updated_at >= created_at),
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    CHECK ((phase = 'NONE') = (current_operation_id IS NULL)),
    CHECK (payload ?& ARRAY['id','version','status','processingPhase','sourceVersion']),
    CHECK (payload->>'id' = id::text),
    CHECK ((payload->>'version')::bigint = version),
    CHECK (payload->>'status' = status AND payload->>'processingPhase' = phase),
    CHECK ((payload->>'sourceVersion')::bigint = source_version)
);
CREATE INDEX g2_application_own ON m2.g2_application(applicant_id, created_at DESC, id);
CREATE INDEX g2_application_scope ON m2.g2_application(room_id, status, created_at DESC, id);
CREATE INDEX g2_application_due ON m2.g2_application(deadline,id)
    WHERE status IN ('PENDING_L1','PENDING_L2','ACQUIRING');
CREATE INDEX g2_application_end_due ON m2.g2_application(end_at,id) WHERE status = 'APPROVED';

CREATE TABLE m2.g2_approval_decision (
    application_id uuid NOT NULL REFERENCES m2.g2_application(id),
    level smallint NOT NULL CHECK (level IN (1,2)),
    decision varchar(10) NOT NULL CHECK (decision IN ('APPROVE','REJECT')),
    actor_id uuid NOT NULL,
    reason varchar(500) NOT NULL CHECK (length(btrim(reason)) > 0),
    decided_at timestamptz NOT NULL,
    PRIMARY KEY(application_id,level),
    UNIQUE(application_id,actor_id)
);

CREATE TABLE m2.g2_application_history (
    id uuid PRIMARY KEY,
    application_id uuid NOT NULL REFERENCES m2.g2_application(id),
    aggregate_version bigint NOT NULL CHECK (aggregate_version > 0),
    actor_id uuid,
    action varchar(100) NOT NULL,
    previous_status varchar(30),
    next_status varchar(30) NOT NULL,
    previous_phase varchar(20),
    next_phase varchar(20) NOT NULL,
    reason varchar(1000),
    occurred_at timestamptz NOT NULL,
    trace_id uuid NOT NULL,
    operation_id uuid,
    audit_event_id uuid NOT NULL,
    UNIQUE(application_id,aggregate_version)
);
CREATE INDEX g2_history_page ON m2.g2_application_history(application_id,occurred_at,id);

CREATE TABLE m2.g2_operation (
    id uuid PRIMARY KEY,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    application_id uuid NOT NULL REFERENCES m2.g2_application(id),
    room_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version > 0),
    actor_id uuid,
    trace_id uuid NOT NULL,
    command_kind varchar(15) NOT NULL CHECK (command_kind IN ('ACQUIRE','RELEASE','EXPIRE')),
    terminal_status varchar(30),
    phase varchar(20) NOT NULL CHECK (phase IN ('ACQUIRING','VERIFYING','RELEASING')),
    status varchar(15) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','SUCCEEDED','BLOCKED')),
    accepted_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL,
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at timestamptz,
    lease_until timestamptz,
    worker_token uuid,
    request_digest char(64) NOT NULL,
    command jsonb NOT NULL CHECK (jsonb_typeof(command) = 'object'),
    error jsonb,
    result jsonb,
    needs_attention boolean NOT NULL DEFAULT false,
    CHECK ((status = 'RUNNING') = (worker_token IS NOT NULL AND lease_until IS NOT NULL)),
    UNIQUE(application_id,id)
);
CREATE INDEX g2_operation_dispatch ON m2.g2_operation(status,next_retry_at,accepted_at,id);
CREATE INDEX g2_operation_scope ON m2.g2_operation(room_id,accepted_at DESC,id);
ALTER TABLE m2.g2_application ADD CONSTRAINT g2_current_operation_owned
    FOREIGN KEY(id,current_operation_id) REFERENCES m2.g2_operation(application_id,id) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE m2.g2_request_intent (
    actor_id uuid NOT NULL,
    method varchar(10) NOT NULL,
    path varchar(300) NOT NULL,
    request_key uuid NOT NULL,
    request_digest char(64) NOT NULL,
    application_id uuid,
    operation_id uuid,
    created_at timestamptz NOT NULL,
    PRIMARY KEY(actor_id,method,path,request_key)
);
CREATE TABLE m2.g2_idempotency_response (
    actor_id uuid NOT NULL,
    method varchar(10) NOT NULL,
    path varchar(300) NOT NULL,
    request_key uuid NOT NULL,
    request_digest char(64) NOT NULL,
    http_status integer NOT NULL CHECK (http_status BETWEEN 200 AND 299),
    response jsonb NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(actor_id,method,path,request_key)
);
CREATE INDEX g2_response_expiry ON m2.g2_idempotency_response(expires_at);

CREATE TABLE m2.g2_event (
    event_id uuid PRIMARY KEY,
    event_type varchar(80) NOT NULL,
    source_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version > 0),
    room_id uuid,
    occurred_at timestamptz NOT NULL,
    envelope jsonb NOT NULL CHECK (jsonb_typeof(envelope) = 'object')
);
CREATE TABLE m2.g2_outbox (
    id uuid PRIMARY KEY,
    event_id uuid NOT NULL REFERENCES m2.g2_event(event_id),
    destination varchar(10) NOT NULL DEFAULT 'G6' CHECK (destination = 'G6'),
    status varchar(15) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','DELIVERED','BLOCKED')),
    accepted_at timestamptz,
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at timestamptz,
    lease_until timestamptz,
    worker_token uuid,
    error jsonb,
    UNIQUE(event_id,destination),
    CHECK ((status = 'RUNNING') = (worker_token IS NOT NULL AND lease_until IS NOT NULL))
);
ALTER TABLE m2.g2_application_history ADD CONSTRAINT g2_history_has_audit_event
    FOREIGN KEY(audit_event_id) REFERENCES m2.g2_event(event_id) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX g2_outbox_dispatch ON m2.g2_outbox(status,next_retry_at,id);

CREATE TABLE m2.g2_inbox (
    event_id uuid PRIMARY KEY,
    application_id uuid NOT NULL,
    room_id uuid NOT NULL,
    request_digest char(64) NOT NULL,
    envelope jsonb NOT NULL,
    accepted_at timestamptz NOT NULL,
    applied_at timestamptz,
    error jsonb
);
CREATE INDEX g2_inbox_unapplied ON m2.g2_inbox(accepted_at,event_id) WHERE applied_at IS NULL;

CREATE FUNCTION m2.g2_reject_history_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'G2 decisions and history are append-only';
END;
$$;
CREATE TRIGGER g2_decision_append_only BEFORE UPDATE OR DELETE ON m2.g2_approval_decision
    FOR EACH ROW EXECUTE FUNCTION m2.g2_reject_history_mutation();
CREATE TRIGGER g2_history_append_only BEFORE UPDATE OR DELETE ON m2.g2_application_history
    FOR EACH ROW EXECUTE FUNCTION m2.g2_reject_history_mutation();

CREATE FUNCTION m2.g2_preserve_application_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.version <> OLD.version + 1 OR
       (NEW.applicant_id,NEW.room_id,NEW.start_at,NEW.end_at,NEW.deadline,NEW.created_at)
       IS DISTINCT FROM
       (OLD.applicant_id,OLD.room_id,OLD.start_at,OLD.end_at,OLD.deadline,OLD.created_at) OR
       (NEW.payload - ARRAY['version','updatedAt','status','processingPhase','sourceVersion','decisions','claim','reason','currentOperationId'])
       IS DISTINCT FROM
       (OLD.payload - ARRAY['version','updatedAt','status','processingPhase','sourceVersion','decisions','claim','reason','currentOperationId']) THEN
        RAISE EXCEPTION 'G2 application snapshot is immutable and transitions require one new version';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g2_application_snapshot_immutable BEFORE UPDATE ON m2.g2_application
    FOR EACH ROW EXECUTE FUNCTION m2.g2_preserve_application_snapshot();

CREATE FUNCTION m2.g2_preserve_accepted_command() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.application_id,NEW.room_id,NEW.source_version,NEW.actor_id,NEW.trace_id,NEW.command_kind,
        NEW.terminal_status,NEW.phase,NEW.accepted_at,NEW.request_digest,NEW.command)
        IS DISTINCT FROM
       (OLD.application_id,OLD.room_id,OLD.source_version,OLD.actor_id,OLD.trace_id,OLD.command_kind,
        OLD.terminal_status,OLD.phase,OLD.accepted_at,OLD.request_digest,OLD.command) THEN
        RAISE EXCEPTION 'An accepted G2 command cannot be retargeted';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g2_operation_command_immutable BEFORE UPDATE ON m2.g2_operation
    FOR EACH ROW EXECUTE FUNCTION m2.g2_preserve_accepted_command();
