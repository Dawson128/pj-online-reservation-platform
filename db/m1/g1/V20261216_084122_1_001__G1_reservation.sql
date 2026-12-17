-- G1 owns these tables. External identifiers are immutable references, not foreign keys.
CREATE TABLE reservation (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL,
    department_snapshot uuid NOT NULL,
    room_id uuid NOT NULL,
    room_code varchar(40) NOT NULL,
    room_name varchar(100) NOT NULL,
    seat_id uuid NOT NULL,
    seat_code varchar(40) NOT NULL,
    start_at timestamptz NOT NULL,
    end_at timestamptz NOT NULL,
    checkin_deadline timestamptz NOT NULL,
    status varchar(24) NOT NULL CHECK (status IN
        ('RESERVED','CHECKED_IN','COMPLETED','CANCELLED_USER','CANCELLED_NO_SHOW','CANCELLED_SYSTEM')),
    checked_in_at timestamptz,
    cancelled_at timestamptz,
    cancel_reason varchar(1000),
    source_type varchar(10),
    source_id uuid,
    config_version bigint NOT NULL CHECK (config_version > 0),
    max_hours smallint NOT NULL CHECK (max_hours BETWEEN 1 AND 8),
    advance_days smallint NOT NULL CHECK (advance_days BETWEEN 1 AND 7),
    early_minutes smallint NOT NULL DEFAULT 15 CHECK (early_minutes = 15),
    late_minutes smallint NOT NULL DEFAULT 15 CHECK (late_minutes = 15),
    violation_id uuid UNIQUE,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CHECK (end_at > start_at AND checkin_deadline = start_at + interval '15 minutes'),
    CHECK ((status LIKE 'CANCELLED%') = (cancelled_at IS NOT NULL)),
    CHECK ((cancelled_at IS NULL) = (cancel_reason IS NULL)),
    CHECK ((source_type IS NULL) = (source_id IS NULL)),
    CHECK ((status = 'CANCELLED_NO_SHOW') = (violation_id IS NOT NULL))
);
CREATE INDEX reservation_owner_window ON reservation(owner_id,start_at,end_at);
CREATE INDEX reservation_room_cursor ON reservation(room_id,id);
CREATE INDEX reservation_pending ON reservation(checkin_deadline) WHERE status='RESERVED';
CREATE INDEX reservation_finishing ON reservation(end_at) WHERE status='CHECKED_IN';

CREATE TABLE reservation_history (
    id uuid PRIMARY KEY,
    reservation_id uuid NOT NULL REFERENCES reservation,
    version bigint NOT NULL CHECK (version > 0),
    actor_id uuid,
    actor_kind varchar(8) NOT NULL,
    action varchar(80) NOT NULL,
    from_status varchar(24),
    to_status varchar(24) NOT NULL,
    effective_at timestamptz NOT NULL,
    processed_at timestamptz NOT NULL,
    reason varchar(1000),
    source_type varchar(10),
    source_id uuid,
    trace_id uuid NOT NULL,
    UNIQUE(reservation_id,version)
);

CREATE TABLE violation (
    id uuid PRIMARY KEY,
    reservation_id uuid UNIQUE NOT NULL REFERENCES reservation,
    owner_id uuid NOT NULL,
    room_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL,
    processed_at timestamptz NOT NULL,
    status varchar(12) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','CORRECTED')),
    reason varchar(1000) NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX violation_owner ON violation(owner_id,occurred_at);
CREATE INDEX violation_room ON violation(room_id,occurred_at);

CREATE TABLE violation_appeal (
    id uuid PRIMARY KEY,
    violation_id uuid NOT NULL UNIQUE REFERENCES violation,
    text varchar(1000) NOT NULL CHECK (length(trim(text)) > 0),
    status varchar(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','KEPT','CORRECTED')),
    decision_reason varchar(1000),
    reviewer_id uuid,
    decided_at timestamptz,
    evidence jsonb NOT NULL DEFAULT '[]',
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE violation_correction (
    id uuid PRIMARY KEY,
    violation_id uuid NOT NULL UNIQUE REFERENCES violation,
    actor_id uuid,
    corrected_at timestamptz NOT NULL DEFAULT now(),
    reason varchar(1000) NOT NULL,
    evidence jsonb NOT NULL CHECK (jsonb_array_length(evidence) BETWEEN 1 AND 20),
    source_type varchar(10),
    source_id uuid
);

CREATE TABLE room_code (
    id uuid PRIMARY KEY,
    room_id uuid NOT NULL,
    local_date date NOT NULL,
    code_hash char(64) NOT NULL,
    encrypted_code bytea NOT NULL,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(room_id,local_date),
    UNIQUE(local_date,code_hash)
);
CREATE TABLE g1_code_failure (
    id uuid PRIMARY KEY,
    room_id uuid NOT NULL,
    owner_id uuid NOT NULL,
    failed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX g1_attempts ON g1_code_failure(owner_id,room_id,failed_at DESC);

CREATE TABLE g1_reminder (
    reservation_id uuid NOT NULL REFERENCES reservation,
    kind varchar(5) NOT NULL CHECK (kind IN ('EARLY','LATE')),
    due_at timestamptz NOT NULL,
    processed_at timestamptz NOT NULL,
    PRIMARY KEY(reservation_id,kind)
);

CREATE TABLE g1_creation_intent (
    id uuid PRIMARY KEY,
    actor_id uuid NOT NULL,
    method varchar(10) NOT NULL,
    canonical_path varchar(300) NOT NULL,
    idem_key uuid NOT NULL,
    request_digest char(64) NOT NULL,
    object_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(actor_id,method,canonical_path,idem_key)
);
CREATE TABLE g1_idempotency (
    id uuid PRIMARY KEY,
    actor_id uuid NOT NULL,
    method varchar(10) NOT NULL,
    canonical_path varchar(300) NOT NULL,
    idem_key uuid NOT NULL,
    request_digest char(64) NOT NULL,
    response_status int NOT NULL,
    response_body jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    UNIQUE(actor_id,method,canonical_path,idem_key)
);
CREATE INDEX g1_cache_expiry ON g1_idempotency(expires_at);

CREATE TABLE g1_operation (
    id uuid PRIMARY KEY,
    version bigint NOT NULL DEFAULT 1 CHECK (version > 0),
    owner_group varchar(2) NOT NULL DEFAULT 'G1' CHECK (owner_group='G1'),
    source_type varchar(10) NOT NULL,
    source_id uuid NOT NULL,
    room_id uuid,
    scope_kind varchar(10) NOT NULL,
    category varchar(24) NOT NULL,
    event_id uuid UNIQUE,
    actor_id uuid,
    operation_id uuid NOT NULL UNIQUE,
    status varchar(12) NOT NULL DEFAULT 'PENDING',
    phase varchar(12) NOT NULL DEFAULT 'NONE',
    request_digest char(64) NOT NULL,
    accepted_at timestamptz NOT NULL DEFAULT now(),
    attempt_count int NOT NULL DEFAULT 0,
    next_retry_at timestamptz,
    error_code varchar(64),
    error_body jsonb,
    needs_attention boolean NOT NULL DEFAULT false,
    result_outcome varchar(20),
    result_ref_type varchar(10),
    result_ref_id uuid,
    result_version bigint,
    effective_at timestamptz,
    status_url varchar(300) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX g1_operation_state ON g1_operation(status,next_retry_at);
CREATE TABLE g1_operation_retry (
    id uuid PRIMARY KEY,
    operation_id uuid NOT NULL REFERENCES g1_operation(operation_id),
    actor_id uuid NOT NULL,
    trace_id uuid NOT NULL,
    reason varchar(1000) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE g1_outbox (
    id uuid PRIMARY KEY,
    event_id uuid NOT NULL UNIQUE,
    event_type varchar(80) NOT NULL,
    aggregate_id uuid NOT NULL,
    aggregate_version bigint NOT NULL,
    room_id uuid,
    occurred_at timestamptz NOT NULL,
    payload jsonb NOT NULL,
    attempt_count int NOT NULL DEFAULT 0,
    next_retry_at timestamptz,
    delivered_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    operation_id uuid NOT NULL UNIQUE REFERENCES g1_operation(operation_id)
);
CREATE INDEX g1_delivery_due ON g1_outbox(next_retry_at,created_at) WHERE delivered_at IS NULL;
CREATE TABLE g1_inbox (
    event_id uuid PRIMARY KEY,
    producer varchar(2) NOT NULL,
    event_type varchar(80) NOT NULL,
    schema_version smallint NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    processed_at timestamptz
);
