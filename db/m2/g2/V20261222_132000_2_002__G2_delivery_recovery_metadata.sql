ALTER TABLE m2.g2_outbox ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK(version>0);
ALTER TABLE m2.g2_outbox ADD COLUMN updated_at timestamptz NOT NULL DEFAULT clock_timestamp();
ALTER TABLE m2.g2_outbox ADD COLUMN needs_attention boolean NOT NULL DEFAULT false;
-- Earlier foundation history rows use occurred_at for both clocks. New writes retain the real effect clock.
ALTER TABLE m2.g2_application_history ADD COLUMN effective_at timestamptz;
ALTER TABLE m2.g2_application_history ADD COLUMN processed_at timestamptz;
CREATE TABLE m2.g2_recovery_request (
    actor_id uuid NOT NULL,
    request_key uuid NOT NULL,
    operation_id uuid NOT NULL,
    request_digest char(64) NOT NULL,
    expected_version bigint NOT NULL CHECK(expected_version>0),
    reason varchar(1000) NOT NULL CHECK(length(btrim(reason))>0),
    accepted_at timestamptz NOT NULL,
    PRIMARY KEY(actor_id,request_key,operation_id)
);
