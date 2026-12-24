#!/usr/bin/env python3
"""First-deployment secrets stay on the target host; never emit values."""
import os
import pathlib
import secrets

root = pathlib.Path(os.environ.get('PJ_DEPLOY_ROOT', '/opt/pj')) / 'shared'
public_ip = os.environ.get('PJ_PUBLIC_IP', '139.9.101.3')
root.mkdir(parents=True, mode=0o700, exist_ok=True)
root.chmod(0o700)
path = root / 'runtime.env'
if path.is_symlink():
    raise ValueError('runtime.env must not be a symbolic link')
if path.exists():
    if path.stat().st_mode & 0o077:
        raise ValueError('Existing runtime.env has unsafe permissions')
    # Append only newly introduced module credentials; database and existing service keys are immutable here.
    names = [line.partition('=')[0] for line in path.read_text().splitlines()
             if line and not line.startswith('#') and '=' in line]
    if len(names) != len(set(names)):
        raise ValueError('Existing runtime.env contains duplicate settings; review it without logging values')
    additions = [name for name in ('G4_SERVICE_G2_TOKEN', 'G6_SERVICE_G2_TOKEN', 'G2_IDEMPOTENCY_HMAC_KEY',
                                   'G3_IDEMPOTENCY_HMAC_KEY')
                 if name not in names]
    if additions:
        descriptor = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW)
        with os.fdopen(descriptor, 'w') as stream:
            stream.write('\n')
            for name in additions:
                stream.write(f'{name}={secrets.token_hex(32)}\n')
        print(f'Retained existing deployment secrets; appended {len(additions)} new module credentials')
    else:
        print('Retained existing deployment secrets; no values changed')
else:
    if (root / 'initial-admin.txt').exists():
        raise ValueError('Runtime configuration is missing but an administrator credential exists; review recovery first')
    values = {}
    for name in '''POSTGRES_PASSWORD APP_M1_PASSWORD MIGRATE_M1_PASSWORD APP_M2_PASSWORD
MIGRATE_M2_PASSWORD APP_M3_PASSWORD MIGRATE_M3_PASSWORD G5_SERVICE_G1_TOKEN
G5_SERVICE_G3_TOKEN G5_SERVICE_G4_TOKEN G5_SERVICE_G6_TOKEN G4_IDEMPOTENCY_HMAC_KEY
G5_IDEMPOTENCY_HMAC_KEY G1_SECRET G4_SERVICE_G3_TOKEN G4_SERVICE_G5_TOKEN
G6_SERVICE_G1_TOKEN G1_SERVICE_G6_TOKEN G6_SERVICE_G4_TOKEN G6_SERVICE_G5_TOKEN
G2_SERVICE_G4_TOKEN G4_SERVICE_G2_TOKEN G6_SERVICE_G2_TOKEN G2_IDEMPOTENCY_HMAC_KEY
G3_IDEMPOTENCY_HMAC_KEY'''.split():
        values[name] = secrets.token_hex(32)
    values.update(G5_BOOTSTRAP_ENABLED='true', G5_BOOTSTRAP_ACCOUNT='admin',
                  G5_BOOTSTRAP_PASSWORD=secrets.token_urlsafe(15),
                  PUBLIC_BASE_URL='https://' + public_ip)
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'w') as stream:
        for key, value in values.items():
            stream.write(f'{key}={value}\n')
    descriptor = os.open(root / 'initial-admin.txt', os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'w') as stream:
        stream.write('account=admin\npassword=' + values['G5_BOOTSTRAP_PASSWORD'] + '\n')
    print('Created target-only secrets and initial administrator credential, mode 0600')
