create table g6_inbox (
    event_id uuid primary key,
    envelope jsonb not null,
    accepted_at timestamptz not null default now()
);

create table g6_audit_event (
    id uuid primary key,
    room_id uuid,
    processed_at timestamptz not null,
    audit jsonb not null
);
create index g6_audit_time on g6_audit_event(processed_at desc,id);
create index g6_audit_trace on g6_audit_event ((audit->>'traceId'));

-- A route is one durable operation per event. Lease tokens fence late responses.
create table g6_operation (
    id uuid primary key,
    event_id uuid not null unique references g6_inbox,
    room_id uuid,
    config_version bigint not null check (config_version > 0),
    retry_limit integer not null check (retry_limit between 0 and 5),
    status text not null default 'PENDING' check(status in ('PENDING','RUNNING','SUCCEEDED','RETRY_WAIT','BLOCKED')),
    version bigint not null default 1,
    attempt_count integer not null default 0,
    failed_since timestamptz,
    error text,
    excluded jsonb not null default '[]',
    next_retry_at timestamptz default now(),
    lease uuid,
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now()
);
create index g6_due on g6_operation(next_retry_at) where next_retry_at is not null;

create table g6_notification (
    id uuid primary key,
    event_id uuid not null references g6_operation(event_id),
    recipient_id uuid not null,
    masked_email text not null,
    status text not null default 'QUEUED' check(status in ('QUEUED','SENDING','SENT','UNKNOWN','FAILED','SKIPPED_SCOPE')),
    version bigint not null default 1,
    last_delivery_outcome text check(last_delivery_outcome in ('ACCEPTED','FAILED','UNKNOWN')),
    error text,
    attempt_count integer not null default 0,
    batch_count integer not null default 0 check(batch_count between 0 and 6),
    next_retry_at timestamptz default now(),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    unique(event_id,recipient_id)
);
create index g6_owner on g6_notification(recipient_id,created_at desc,id);

create table g6_delivery_attempt (
    id uuid primary key,
    notification_id uuid not null references g6_notification,
    sequence integer not null check (sequence > 0),
    attempted_at timestamptz not null default now(),
    finished_at timestamptz,
    outcome text check(outcome in ('ACCEPTED','FAILED','UNKNOWN')),
    error text,
    possible_duplicate boolean not null,
    checked_at timestamptz,
    reminder_checked_at timestamptz,
    account_version bigint,
    permission_version bigint,
    unique(notification_id,sequence)
);
create table g6_idempotency (
    actor_id uuid not null,
    target uuid not null,
    retry_type text not null,
    idem_key uuid not null,
    digest bytea not null,
    response jsonb not null,
    created_at timestamptz not null default now(),
    primary key (actor_id,target,retry_type,idem_key)
);
