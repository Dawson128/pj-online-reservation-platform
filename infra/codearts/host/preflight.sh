#!/usr/bin/env bash
# Read-only inventory for the Ubuntu 22.04 test deployment host.
# Run on the target host after login and Docker Engine / Compose installation.
set -eu
failed=0
pass() { printf 'PASS %s\n' "$1"; }
fail() { printf 'FAIL %s\n' "$1"; failed=1; }

if [ -r /etc/os-release ]; then
  . /etc/os-release
  if [ "${ID:-}" = ubuntu ] && [ "${VERSION_ID:-}" = 22.04 ]; then
    pass 'Ubuntu 22.04'
  else
    fail 'Expected Ubuntu 22.04'
  fi
else
  fail '/etc/os-release unavailable'
fi
[ "$(uname -m)" = x86_64 ] && pass 'x86_64' || fail 'Expected x86_64'
memory_kib=$(awk '/^MemTotal:/ {print $2}' /proc/meminfo)
[ "$memory_kib" -ge 7340032 ] && pass 'At least 7 GiB visible RAM' || fail 'Visible RAM below 7 GiB'
disk_kib=$(df -Pk / | awk 'END {print $4}')
[ "$disk_kib" -ge 15728640 ] && pass 'At least 15 GiB free on root filesystem' || fail 'Root filesystem free space below 15 GiB'

for executable in curl tar sha256sum flock python3; do
  command -v "$executable" >/dev/null 2>&1 && pass "$executable installed" || fail "$executable missing"
done
if command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet ssh; then
  pass 'SSH service active locally (does not prove CodeArts connectivity)'
else
  fail 'SSH service not active or cannot be checked'
fi
host_tools=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if python3 "$host_tools/configure-ssh-keepalive.py" --check; then
  pass 'SSH encrypted keepalive ready for long CodeArts downloads'
else
  fail 'SSH keepalive is not configured; review and run host setup with --apply'
fi
if command -v docker >/dev/null 2>&1; then
  docker info >/dev/null 2>&1 && pass 'Docker daemon accessible' || fail 'Docker daemon inaccessible for this user'
  docker compose version >/dev/null 2>&1 && pass 'Docker Compose plugin available' || fail 'Docker Compose plugin missing'
else
  fail 'Docker not installed'
fi
printf 'This inventory does not verify public reachability, secret handling, TLS, app health, or CodeArts deployment.\n'
exit "$failed"
