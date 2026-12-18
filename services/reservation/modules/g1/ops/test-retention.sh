#!/usr/bin/env bash
# Local isolated rehearsal only. Never reuse or reset an existing database.
set -euo pipefail
cd "$(dirname "$0")"
pg=(docker exec -i g1finish-postgres-1)
db="pj_g1_retention_it_tmp_${RANDOM}_$$"
"${pg[@]}" createdb -U postgres -T template0 "$db"
trap '"${pg[@]}" dropdb -U postgres "$db"' EXIT
sql() { "${pg[@]}" psql -X -qAt -U postgres -d "$db" -v ON_ERROR_STOP=on "$@"; }
sql -c 'select version(),clock_timestamp()'
{
    echo 'CREATE SCHEMA m1 AUTHORIZATION migrate_m1; SET SESSION AUTHORIZATION migrate_m1; SET search_path=m1;'
    cat ../../../../../db/m1/g1/V*.sql
    echo
    cat synthetic.sql
} | sql
sql -c 'CREATE TABLE m1.g1_test_sentinel AS SELECT 42 AS n'
oid=$(sql -c "select oid from pg_database where datname=current_database()")
early=$(sql -c "select to_char(now() at time zone 'Asia/Shanghai'-interval '89 days','YYYY-MM-DD\"T\"HH24:MI:SS+08:00')")
due=$(sql -c "select to_char(now() at time zone 'Asia/Shanghai'-interval '90 days','YYYY-MM-DD\"T\"HH24:MI:SS+08:00')")
batch=$(sql -c 'select gen_random_uuid()')
# Simulated external evidence digest. No backup was destroyed.
receipt=$(sql -c "select encode(sha256('synthetic receipt'::bytea),'hex')")
run() {
    local role=$1
    shift
    { echo "SET SESSION AUTHORIZATION $role;"; cat retention.sql; } | sql \
        -v target_db="$db" -v target_oid="$oid" -v batch_id="$batch" -v course_end="$due" \
        -v receipt_sha256="$receipt" -v mode=purge -v catalog=RECOVERY_REVOKED \
        -v confirmation="PURGE-G1/$db/$batch" "$@"
}
# Derive the oracle independently from all tables installed by the G1 migrations.
check_data() {
    local actual expected
    actual=$(sql <<'SQL'
SELECT format('SELECT count(*) FROM m1.%I;',tablename)
FROM pg_tables WHERE schemaname='m1' AND tablename <> 'g1_test_sentinel' ORDER BY tablename
\gexec
SQL
)
    expected=$(for ((i=0; i<14; ++i)); do echo "$1"; done)
    [[ "$actual" = "$expected" ]]
    [[ $(sql -c 'select n from m1.g1_test_sentinel') = 42 ]]
}
deny() {
    local case_id=$1 message=$2 output
    shift 2
    if output=$(run "$@" 2>&1); then echo "unexpected success: $case_id"; exit 1; fi
    [[ "$output" = *"$message"* ]] || { echo "$output"; exit 1; }
    check_data 1
    echo "$case_id PASS denied, 14 rows intact ($message)"
}
check_data 1
deny R01 'period still active' migrate_m1 -v course_end="$early"
deny R02 'invalid authorization' app_m1
deny R03 'invalid authorization' migrate_m1 -v target_oid=0
deny R04 'invalid authorization' migrate_m1 -v receipt_sha256=
deny R05 'invalid mode' migrate_m1 -v confirmation=no
deny R06 'invalid mode' migrate_m1 -v catalog=RESTORABLE
deny R07 'identity restore denied' migrate_m1 -v mode=restore-check -v catalog=RESTORABLE
deny R08 'invalid mode' migrate_m1 -v mode=restore-check -v course_end="$early"
deny R13 'invalid authorization' migrate_m1 -v target_db=invalid
deny R14 'invalid authorization' migrate_m1 -v batch_id=
deny R15 'invalid authorization' migrate_m1 -v course_end=2000-01-01
[[ $(run migrate_m1 -v mode=restore-check -v catalog=RESTORABLE -v course_end="$early") = G1_RESTORE_PRECHECK_ONLY* ]]
check_data 1
echo 'R09 PASS pre-expiry restore precheck, 14 rows intact'
sql <<'SQL'
CREATE FUNCTION m1.g1_test_failure() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'synthetic post-truncate failure'; END $$;
CREATE TRIGGER g1_test_abort AFTER TRUNCATE ON m1.reservation
FOR EACH STATEMENT EXECUTE FUNCTION m1.g1_test_failure();
SQL
deny R10 'synthetic post-truncate failure' migrate_m1
sql -c 'DROP TRIGGER g1_test_abort ON m1.reservation'
for count in 14 0; do
    result=$(run migrate_m1)
    [[ "$result" = "G1_PURGED|$batch|"*"|$receipt|$count" ]]
    check_data 0
    echo "R11 PASS $result"
done
if output=$(run migrate_m1 -v mode=restore-check -v catalog=RESTORABLE 2>&1); then exit 1; fi
[[ "$output" = *'identity restore denied'* ]]
check_data 0
echo 'R12 PASS post-purge expired identity restore precheck denied, 14 tables empty, sentinel intact'
