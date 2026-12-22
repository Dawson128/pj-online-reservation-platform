#!/usr/bin/env bash
# Run once after reviewing these trusted bootstrap files. Does not deploy an artifact.
set -euo pipefail
umask 077
root=${PJ_DEPLOY_ROOT:-/opt/pj}
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
install -d -m 0700 "$root/bin" "$root/shared" "$root/incoming/codearts"
exec 9>"$root/shared/deploy.lock"
flock -w 1800 9
for file in deploy.sh verify-bundle.py; do
  if [ -f "$root/bin/$file" ]; then
    cp -p -- "$root/bin/$file" "$root/bin/$file.before-codearts-versioning"
  fi
  install -m 0700 "$source_dir/$file" "$root/bin/$file.next"
  mv -f -- "$root/bin/$file.next" "$root/bin/$file"
done
python3 -m py_compile "$root/bin/verify-bundle.py"
bash -n "$root/bin/deploy.sh"
printf 'Installed trusted bootstrap; release logic will come from each verified artifact\n'
