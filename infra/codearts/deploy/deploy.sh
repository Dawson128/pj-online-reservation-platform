#!/usr/bin/env bash
# Stable, root-installed entrypoint. Versioned release code comes from the verified build.
set -euo pipefail
umask 077
root=${PJ_DEPLOY_ROOT:-/opt/pj}
tools=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
artifact=$(realpath -e -- "${1:?Exact associated-build artifact path required}")
case "$artifact" in "$root"/incoming/*/pj-build.tar.gz) ;; *) echo 'Invalid incoming artifact path' >&2; exit 2;; esac
install -d -m 0700 "$root/releases" "$root/shared" "$root/backups" "$root/incoming/.snapshots"
exec 9>"$root/shared/deploy.lock"
flock -w "${PJ_DEPLOY_LOCK_TIMEOUT:-1800}" 9
if [ -e "$root/shared/deployment-in-progress" ]; then
  echo 'Previous release did not finish; inspect recovery state before acknowledging the marker' >&2
  exit 4
fi
identifier="$(date -u +%Y%m%dT%H%M%SZ)-$(cat /proc/sys/kernel/random/uuid)"
snapshot="$root/incoming/.snapshots/$identifier"
install -d -m 0700 "$snapshot"
cp -- "$artifact" "$snapshot/pj-build.tar.gz"
artifact="$snapshot/pj-build.tar.gz"
release="$root/releases/$identifier"
commit=$(python3 "$tools/verify-bundle.py" "$artifact" "$release")
if [ -n "${PJ_EXPECTED_COMMIT:-}" ] && [ "$commit" != "$PJ_EXPECTED_COMMIT" ]; then
  echo 'Associated source commit mismatch; deployment blocked' >&2; exit 3
fi
if [ -n "${PJ_EXPECTED_SHA256:-}" ]; then
  printf '%s  %s\n' "$PJ_EXPECTED_SHA256" "$artifact" | sha256sum --check --status
fi
test -f "$release/infra/codearts/deploy/release.sh"
printf 'Verified complete build artifact for source %s\n' "$commit"
export PJ_DEPLOY_ROOT="$root" PJ_DEPLOY_LOCK_FD=9
# FD 9 remains held across validation, migrations, replacement and smoke tests.
exec bash "$release/infra/codearts/deploy/release.sh" "$artifact" "$release"
