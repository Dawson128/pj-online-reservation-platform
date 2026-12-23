-- G4's own immutable M2 source snapshot and exact per-operation reply.
-- No foreign schema/table reference and no second resource occupancy ledger.
CREATE TABLE g4_whole_snapshot (
    source_id uuid PRIMARY KEY,
    room_id uuid NOT NULL REFERENCES room(id),
    application jsonb NOT NULL CHECK (jsonb_typeof(application)='object'),
    created_at timestamptz NOT NULL
);
CREATE TABLE g4_whole_adjudication (
    operation_id uuid PRIMARY KEY REFERENCES claim_operation_result(operation_id),
    source_id uuid NOT NULL REFERENCES g4_whole_snapshot(source_id),
    room_id uuid NOT NULL REFERENCES room(id),
    source_version bigint NOT NULL CHECK(source_version>0),
    request_digest char(64) NOT NULL,
    http_status integer NOT NULL CHECK(http_status IN (200,409,422)),
    kind varchar(10) NOT NULL CHECK(kind IN ('APPLIED','DECLINED')),
    result jsonb NOT NULL,
    error jsonb,
    expiry_outcome varchar(20) CHECK(expiry_outcome IN ('ALREADY_APPROVED','TERMINAL','EXPIRED')),
    created_at timestamptz NOT NULL,
    CHECK((kind='DECLINED')=(error IS NOT NULL))
);
CREATE INDEX g4_whole_source_results ON g4_whole_adjudication(source_id,created_at DESC,operation_id);
CREATE FUNCTION g4_preserve_whole_fact() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'G4 whole source snapshots and adjudications are immutable'; END;
$$;
CREATE TRIGGER g4_whole_snapshot_immutable BEFORE UPDATE OR DELETE ON g4_whole_snapshot
    FOR EACH ROW EXECUTE FUNCTION g4_preserve_whole_fact();
CREATE TRIGGER g4_whole_adjudication_immutable BEFORE UPDATE OR DELETE ON g4_whole_adjudication
    FOR EACH ROW EXECUTE FUNCTION g4_preserve_whole_fact();
