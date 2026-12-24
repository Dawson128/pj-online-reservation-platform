-- Outbox recovery has its own optimistic version; it never creates another business decision.
ALTER TABLE g3_outbox ADD COLUMN version bigint NOT NULL DEFAULT 1 CHECK (version > 0);
ALTER TABLE g3_outbox ADD COLUMN updated_at timestamptz NOT NULL DEFAULT clock_timestamp();
CREATE TRIGGER g3_intent_append_only BEFORE UPDATE OR DELETE ON g3_request_intent
    FOR EACH ROW EXECUTE FUNCTION g3_reject_history_mutation();
