#!/usr/bin/env bash
# Synthetic G1-only round trip. Never selects, alters or drops an existing database.
set -euo pipefail
umask 077
: "${G1_OPS_ISOLATED:?set to YES for an authorized isolated PostgreSQL container}"
[[ "$G1_OPS_ISOLATED" = YES ]]
: "${POSTGRES_CONTAINER:?explicit isolated container required}"
[[ "$POSTGRES_CONTAINER" =~ ^[A-Za-z0-9][A-Za-z0-9_.-]+$ ]]
cd "$(dirname "$0")"
pg=(docker exec -i "$POSTGRES_CONTAINER")
workspace=$(mktemp -d "${TMPDIR:-/tmp}/g1-ops.XXXXXXXX")
source_db="g1_ops_src_${RANDOM}_$$"
restore_db="g1_ops_dst_${RANDOM}_$$"
source_created=0
restore_created=0
cleanup() {
    local code=$?
    trap - EXIT
    if [[ $restore_created = 1 ]]; then "${pg[@]}" dropdb -U postgres "$restore_db" || code=1; fi
    if [[ $source_created = 1 ]]; then "${pg[@]}" dropdb -U postgres "$source_db" || code=1; fi
    rm -rf -- "$workspace"
    exit "$code"
}
trap cleanup EXIT
"${pg[@]}" createdb -U postgres -T template0 "$source_db"
source_created=1
"${pg[@]}" createdb -U postgres -T template0 "$restore_db"
restore_created=1
sql() { "${pg[@]}" psql -X -qAt -U postgres -d "$1" -v ON_ERROR_STOP=on; }
{
    echo 'CREATE SCHEMA m1; SET search_path=m1;'
    cat ../../../../../db/m1/g1/V*.sql
    echo
    cat synthetic.sql
} | sql "$source_db" > "$workspace/setup.log"
# Hash every row of every G1 table (including IDs, payloads and history), never print contents.
summary() {
    sql "$1" <<'SQL'
SELECT format('SELECT %L, count(*), md5(coalesce(string_agg(row_to_json(t)::text, E''\n'' ORDER BY row_to_json(t)::text),'''')) FROM m1.%I t;', tablename, tablename)
FROM pg_tables WHERE schemaname='m1' ORDER BY tablename
\gexec
SQL
}
summary "$source_db" > "$workspace/before"
[[ $(wc -l < "$workspace/before" | tr -d ' ') = 14 ]]
[[ $(awk -F'|' '$2 != 1 {n++} END {print n+0}' "$workspace/before") = 0 ]]
openssl rand -hex 32 > "$workspace/key"
"${pg[@]}" pg_dump -U postgres -d "$source_db" -Fc --no-owner --no-acl |
    openssl enc -aes-256-cbc -salt -pbkdf2 -pass "file:$workspace/key" -out "$workspace/backup.enc"
openssl enc -d -aes-256-cbc -pbkdf2 -pass "file:$workspace/key" -in "$workspace/backup.enc" |
    "${pg[@]}" pg_restore -U postgres -d "$restore_db" --no-owner --no-acl --exit-on-error
summary "$restore_db" > "$workspace/after"
cmp "$workspace/before" "$workspace/after"
"${pg[@]}" psql -X -qAt -U postgres -d "$restore_db" -v target_db="$restore_db" -f - < db-read-probe.sql
printf '%s\n' 'G1_SYNTHETIC_BACKUP_RESTORE_PASS: 14 tables, exact row fingerprints; not eight-day or platform evidence'
