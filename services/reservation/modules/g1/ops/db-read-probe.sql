-- Use psql -X -v target_db=<approved isolated database>. No mutation or cross-owner SQL.
\set ON_ERROR_STOP on
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '5s';
SET LOCAL lock_timeout = '1s';
SELECT current_database() = :'target_db' AS target_matches \gset
\if :target_matches
\else
    -- psql 17 ignores arguments to \quit. ON_ERROR_STOP must see an SQL error.
    DO $$ BEGIN RAISE EXCEPTION 'G1_PROBE_WRONG_DATABASE'; END $$;
\endif
-- Read real G1 relations, do not return personal identifiers or contents.
SELECT 'G1_DATABASE_READABLE' AS result, current_database() AS database,
       current_setting('transaction_read_only') AS read_only,
       clock_timestamp() AS checked_at,
       (SELECT count(*) FROM m1.reservation) AS reservations,
       (SELECT count(*) FROM m1.g1_outbox) AS outbox,
       (SELECT count(*) FROM m1.g1_inbox) AS inbox;
COMMIT;
