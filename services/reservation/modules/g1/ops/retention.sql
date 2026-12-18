-- G1, REQ-ETH-006. Run only via psql -X -f against one dedicated deployment.
-- The course end, target and clearance come from the protected external register.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL TIME ZONE 'Asia/Shanghai';
SET LOCAL statement_timeout = '60s';

-- Missing variables are SQL errors. Do not allow a role assumed by an app session.
SELECT current_user = 'migrate_m1' AND session_user = current_user
       AND current_database() = :'target_db'
       AND (SELECT oid FROM pg_database WHERE datname = current_database()) = :'target_oid'::oid
       AND :'course_end' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}[+]08:00$'
       AND to_char(:'course_end'::timestamptz, 'YYYY-MM-DD"T"HH24:MI:SSOF') || ':00' = :'course_end'
       AND :'batch_id' ~ '^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$'
       AND :'receipt_sha256' ~ '^[0-9a-f]{64}$'
       AND :'receipt_sha256' <> repeat('0',64) AS authorized_target,
       clock_timestamp() >= :'course_end'::timestamptz + interval '90 days' AS expired,
       :'mode' = 'restore-check' AND :'catalog' = 'RESTORABLE' AS check_restore,
       :'mode' = 'purge' AND :'catalog' = 'RECOVERY_REVOKED'
       AND :'confirmation' = 'PURGE-G1/' || :'target_db' || '/' || :'batch_id' AS purge
\gset
\if :authorized_target
\else
    DO $$ BEGIN RAISE EXCEPTION 'G1 invalid authorization, target or manifest'; END $$;
\endif

\if :check_restore
    \if :expired
        DO $$ BEGIN RAISE EXCEPTION 'G1 retention expired, identity restore denied'; END $$;
    \endif
    COMMIT;
    SELECT 'G1_RESTORE_PRECHECK_ONLY' AS result, :'batch_id' AS batch_id, clock_timestamp() AS checked_at;
    \quit
\endif
\if :purge
\else
    DO $$ BEGIN RAISE EXCEPTION 'G1 invalid mode, catalog or confirmation'; END $$;
\endif
\if :expired
\else
    DO $$ BEGIN RAISE EXCEPTION 'G1 retention period still active'; END $$;
\endif

-- Explicit allowlist from V20261216_084122_1_001. No CASCADE or other owners.
-- Fail on concurrent use. RESTRICT stops any unlisted foreign-key dependency.
DO $cleanup$
DECLARE
    tables text[] := ARRAY[
        'reservation','reservation_history','violation','violation_appeal',
        'violation_correction','room_code','g1_code_failure','g1_reminder',
        'g1_creation_intent','g1_idempotency','g1_operation','g1_operation_retry',
        'g1_outbox','g1_inbox'
    ];
    targets text;
    item text;
    n bigint;
    total bigint := 0;
BEGIN
    SELECT string_agg(format('ONLY m1.%I', name), ', ' ORDER BY name)
        INTO targets FROM unnest(tables) AS t(name);
    EXECUTE 'LOCK TABLE ' || targets || ' IN ACCESS EXCLUSIVE MODE NOWAIT';
    FOREACH item IN ARRAY tables LOOP
        EXECUTE format('SELECT count(*) FROM ONLY m1.%I', item) INTO n;
        total := total + n;
    END LOOP;
    EXECUTE 'TRUNCATE TABLE ' || targets || ' RESTRICT';
    FOREACH item IN ARRAY tables LOOP
        EXECUTE format('SELECT count(*) FROM ONLY m1.%I', item) INTO n;
        IF n <> 0 THEN RAISE EXCEPTION 'G1 residual data'; END IF;
    END LOOP;
    PERFORM set_config('g1.removed_rows', total::text, true);
END $cleanup$;
SELECT current_setting('g1.removed_rows') AS removed_rows
\gset
COMMIT;
SELECT 'G1_PURGED' AS result, :'batch_id' AS batch_id, clock_timestamp() AS finished_at,
       :'receipt_sha256' AS receipt_sha256, :'removed_rows'::bigint AS removed_rows;
