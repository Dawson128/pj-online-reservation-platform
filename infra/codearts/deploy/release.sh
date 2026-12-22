#!/usr/bin/env bash
# Called only by the trusted entrypoint, with its inherited deployment lock.
set -euo pipefail
umask 077
root=${PJ_DEPLOY_ROOT:-/opt/pj}
public_ip=${PJ_PUBLIC_IP:-139.9.101.3}
artifact=$(realpath -e -- "${1:?Artifact snapshot required}")
release=$(realpath -e -- "${2:?Verified release directory required}")
tools="$release/infra/codearts/deploy"
case "$release" in "$root"/releases/*) ;; *) exit 2;; esac
case "$artifact" in "$root"/incoming/.snapshots/*/pj-build.tar.gz) ;; *) exit 2;; esac
test "${PJ_DEPLOY_LOCK_FD:-}" = 9
test "$(readlink /proc/$$/fd/9)" = "$root/shared/deploy.lock"
flock --exclusive --nonblock 9
python3 - "$public_ip" <<'PY'
import ipaddress,sys
if ipaddress.ip_address(sys.argv[1]).version != 4: raise ValueError('IPv4 test target required')
PY
test -s "/etc/letsencrypt/live/$public_ip/fullchain.pem"
commit=$(cat "$release/source-commit.txt")
python3 "$tools/init-runtime-env.py"
docker load --input "$release/runtime-images.tar"
python3 "$tools/prepare-compose.py" "$release" "$public_ip"
compose=(docker compose --project-name pj-test -f "$release/compose.json")
"${compose[@]}" config --quiet
if [ -L "$root/current" ]; then
  previous=$(readlink -f "$root/current")
  case "$previous" in "$root"/releases/*) ;; *) echo 'Invalid previous release' >&2; exit 3;; esac
  backup="$root/backups/pre-${commit}-$(date -u +%Y%m%dT%H%M%SZ).dump"
  docker compose --project-name pj-test -f "$previous/compose.json" exec -T postgres \
    pg_dump -U postgres -d campus -Fc </dev/null > "$backup"
  test -s "$backup"
  docker compose --project-name pj-test -f "$previous/compose.json" exec -T postgres \
    pg_restore --list < "$backup" >/dev/null
fi
replacement_started=false
on_exit() {
  result=$?
  if [ "$result" -ne 0 ] && [ "$replacement_started" = true ]; then
    "${compose[@]}" stop web reservation approval maintenance >/dev/null 2>&1 || true
    printf 'Release failed; application processes stopped, database retained, recovery marker kept.\n' >&2
  fi
  exit "$result"
}
trap on_exit EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
printf 'commit=%s\nrelease=%s\n' "$commit" "$release" > "$root/shared/deployment-in-progress"
replacement_started=true
# Keep the old public gateway closed while replacing the common service batch.
"${compose[@]}" stop web
"${compose[@]}" up --detach --no-build --pull never --wait --wait-timeout 300
if [ ! -L "$root/current" ] || grep -q '^PJ_SMOKE_ACCOUNT=.' "$root/shared/runtime.env"; then
  python3 "$tools/smoke-https.py"
else
  python3 "$tools/smoke-https.py" --health-only
fi
"${compose[@]}" exec -T postgres psql -U postgres -d campus -v ON_ERROR_STOP=1 -Atc \
  "SELECT json_build_object(
     'm1',(SELECT json_agg(version ORDER BY installed_rank) FROM m1.flyway_schema_history WHERE success AND version IS NOT NULL),
     'm2',(SELECT json_agg(version ORDER BY installed_rank) FROM m2.flyway_schema_history WHERE success AND version IS NOT NULL),
     'm3',(SELECT json_agg(version ORDER BY installed_rank) FROM m3.flyway_schema_history WHERE success AND version IS NOT NULL));" \
  </dev/null > "$release/migration-versions.json"
python3 - "$release" "$artifact" "$root" <<'PY'
import datetime,hashlib,json,pathlib,sys
release,artifact,root=map(pathlib.Path,sys.argv[1:])
record=json.loads((release/'image-manifest.json').read_text())
versions=json.loads((release/'migration-versions.json').read_text())
if set(versions) != {'m1','m2','m3'} or not all(versions.values()):
    raise ValueError('Missing applied service migrations')
record.update(status='healthy',validatedAt=datetime.datetime.now(datetime.timezone.utc).isoformat(),migrationVersions=versions)
digest=hashlib.sha256()
with artifact.open('rb') as stream:
    for block in iter(lambda:stream.read(1024*1024),b''): digest.update(block)
record['artifactSha256']=digest.hexdigest()
(release/'deployment.json').write_text(json.dumps(record,indent=2)+'\n')
(release/'migration-counts.txt').write_text(''.join(str(len(versions[name]))+'\n' for name in ('m1','m2','m3')))
env=root/'shared/runtime.env'
replacement=env.with_suffix('.env.next')
replacement.write_text(env.read_text().replace('G5_BOOTSTRAP_ENABLED=true\n','G5_BOOTSTRAP_ENABLED=false\n'))
replacement.chmod(0o600)
replacement.replace(env)
PY
if [ -L "$root/current" ]; then
  ln -sfn "$(readlink -f "$root/current")" "$root/previous.next"
  mv -Tf "$root/previous.next" "$root/previous"
fi
ln -s "$release" "$root/current.next"
mv -Tf "$root/current.next" "$root/current"
rm -- "$root/shared/deployment-in-progress"
printf 'DEPLOYMENT_SUCCESS commit=%s url=https://%s\n' "$commit" "$public_ip"
