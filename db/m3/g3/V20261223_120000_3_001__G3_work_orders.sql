-- G3 owns only g3_* objects. External account/room ids have no cross-owner FK.
-- Unqualified names follow the m3 Flyway search path, matching existing G6 migrations
-- so an empty maintenance test database can apply the full m3 history.
CREATE TABLE g3_work_order (
    id uuid PRIMARY KEY,
    version bigint NOT NULL CHECK (version > 0),
    reporter_id uuid NOT NULL,
    room_id uuid NOT NULL,
    seat_id uuid,
    status varchar(30) NOT NULL CHECK (status IN ('SUBMITTED','ASSIGNED','STARTING','REPAIRING',
        'PENDING_ACCEPTANCE','ACCEPTING','ACCEPTED','CANCELLED','CLOSED')),
    phase varchar(20) NOT NULL CHECK (phase IN ('NONE','STARTING','ACCEPTING','VERIFYING')),
    assignee_id uuid,
    source_version bigint NOT NULL CHECK (source_version > 0),
    current_operation_id uuid,
    created_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL CHECK (updated_at >= created_at),
    first_repair_started_at timestamptz,
    accepted_at timestamptz,
    payload jsonb NOT NULL CHECK (jsonb_typeof(payload) = 'object'),
    CHECK ((phase = 'NONE') = (current_operation_id IS NULL)),
    CHECK (payload ?& ARRAY['id','version','status','processingPhase','sourceVersion']),
    CHECK (payload->>'id' = id::text),
    CHECK ((payload->>'version')::bigint = version),
    CHECK (payload->>'status' = status AND payload->>'processingPhase' = phase),
    CHECK ((payload->>'sourceVersion')::bigint = source_version)
);
CREATE INDEX g3_work_order_own ON g3_work_order(reporter_id, created_at DESC, id);
CREATE INDEX g3_work_order_assigned ON g3_work_order(assignee_id, created_at DESC, id);
CREATE INDEX g3_work_order_scope ON g3_work_order(room_id, status, created_at DESC, id);
CREATE INDEX g3_work_order_unassigned ON g3_work_order(created_at, id)
    WHERE status = 'SUBMITTED' AND assignee_id IS NULL;
CREATE INDEX g3_work_order_overdue ON g3_work_order(first_repair_started_at, id)
    WHERE first_repair_started_at IS NOT NULL AND status <> 'ACCEPTED';

CREATE TABLE g3_work_order_history (
    id uuid PRIMARY KEY,
    work_order_id uuid NOT NULL REFERENCES g3_work_order(id),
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
    UNIQUE(work_order_id, aggregate_version)
);
CREATE INDEX g3_history_page ON g3_work_order_history(work_order_id, occurred_at, id);

CREATE TABLE g3_operation (
    id uuid PRIMARY KEY,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    work_order_id uuid NOT NULL REFERENCES g3_work_order(id),
    room_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version > 0),
    actor_id uuid,
    trace_id uuid NOT NULL,
    command_kind varchar(15) NOT NULL CHECK (command_kind IN ('START','ACCEPT')),
    desired_state varchar(15) NOT NULL CHECK (desired_state IN ('ACTIVE','RELEASED')),
    phase varchar(20) NOT NULL CHECK (phase IN ('STARTING','ACCEPTING')),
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
    UNIQUE(work_order_id, id)
);
CREATE INDEX g3_operation_dispatch ON g3_operation(status, next_retry_at, accepted_at, id);
CREATE INDEX g3_operation_scope ON g3_operation(room_id, accepted_at DESC, id);
ALTER TABLE g3_work_order ADD CONSTRAINT g3_current_operation_owned
    FOREIGN KEY(id, current_operation_id) REFERENCES g3_operation(work_order_id, id) DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE g3_request_intent (
    actor_id uuid NOT NULL,
    method varchar(10) NOT NULL,
    path varchar(300) NOT NULL,
    request_key uuid NOT NULL,
    request_digest char(64) NOT NULL,
    work_order_id uuid,
    operation_id uuid,
    created_at timestamptz NOT NULL,
    PRIMARY KEY(actor_id, method, path, request_key)
);
CREATE TABLE g3_idempotency_response (
    actor_id uuid NOT NULL,
    method varchar(10) NOT NULL,
    path varchar(300) NOT NULL,
    request_key uuid NOT NULL,
    request_digest char(64) NOT NULL,
    http_status integer NOT NULL CHECK (http_status BETWEEN 200 AND 299),
    response jsonb NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY(actor_id, method, path, request_key)
);
CREATE INDEX g3_response_expiry ON g3_idempotency_response(expires_at);

CREATE TABLE g3_event (
    event_id uuid PRIMARY KEY,
    event_type varchar(80) NOT NULL,
    source_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version > 0),
    room_id uuid,
    occurred_at timestamptz NOT NULL,
    envelope jsonb NOT NULL CHECK (jsonb_typeof(envelope) = 'object')
);
CREATE TABLE g3_outbox (
    id uuid PRIMARY KEY,
    event_id uuid NOT NULL REFERENCES g3_event(event_id),
    destination varchar(10) NOT NULL DEFAULT 'G6' CHECK (destination = 'G6'),
    status varchar(15) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','RUNNING','RETRY_WAIT','DELIVERED','BLOCKED')),
    accepted_at timestamptz,
    attempt_count integer NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    next_retry_at timestamptz,
    lease_until timestamptz,
    worker_token uuid,
    error jsonb,
    UNIQUE(event_id, destination),
    CHECK ((status = 'RUNNING') = (worker_token IS NOT NULL AND lease_until IS NOT NULL))
);
ALTER TABLE g3_work_order_history ADD CONSTRAINT g3_history_has_audit_event
    FOREIGN KEY(audit_event_id) REFERENCES g3_event(event_id) DEFERRABLE INITIALLY DEFERRED;
CREATE INDEX g3_outbox_dispatch ON g3_outbox(status, next_retry_at, id);

CREATE FUNCTION g3_reject_history_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'G3 history is append-only';
END;
$$;
CREATE TRIGGER g3_history_append_only BEFORE UPDATE OR DELETE ON g3_work_order_history
    FOR EACH ROW EXECUTE FUNCTION g3_reject_history_mutation();

CREATE FUNCTION g3_preserve_work_order_snapshot() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.version <> OLD.version + 1 OR
       (NEW.reporter_id, NEW.room_id, NEW.seat_id, NEW.created_at)
       IS DISTINCT FROM
       (OLD.reporter_id, OLD.room_id, OLD.seat_id, OLD.created_at) OR
       (NEW.payload - ARRAY['version','updatedAt','status','processingPhase','sourceVersion','assigneeId',
            'firstRepairStartedAt','acceptedAt','claim','currentOperationId','escalations','evaluation',
            'actualRepairerIds','acceptancePassed','acceptanceReason','acceptanceActorId'])
       IS DISTINCT FROM
       (OLD.payload - ARRAY['version','updatedAt','status','processingPhase','sourceVersion','assigneeId',
            'firstRepairStartedAt','acceptedAt','claim','currentOperationId','escalations','evaluation',
            'actualRepairerIds','acceptancePassed','acceptanceReason','acceptanceActorId']) THEN
        RAISE EXCEPTION 'G3 work order snapshot is immutable and transitions require one new version';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g3_work_order_snapshot_immutable BEFORE UPDATE ON g3_work_order
    FOR EACH ROW EXECUTE FUNCTION g3_preserve_work_order_snapshot();

CREATE FUNCTION g3_preserve_accepted_command() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.work_order_id, NEW.room_id, NEW.source_version, NEW.actor_id, NEW.trace_id, NEW.command_kind,
        NEW.desired_state, NEW.phase, NEW.accepted_at, NEW.request_digest, NEW.command)
        IS DISTINCT FROM
       (OLD.work_order_id, OLD.room_id, OLD.source_version, OLD.actor_id, OLD.trace_id, OLD.command_kind,
        OLD.desired_state, OLD.phase, OLD.accepted_at, OLD.request_digest, OLD.command) THEN
        RAISE EXCEPTION 'An accepted G3 command cannot be retargeted';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER g3_operation_command_immutable BEFORE UPDATE ON g3_operation
    FOR EACH ROW EXECUTE FUNCTION g3_preserve_accepted_command();
