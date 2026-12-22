#!/usr/bin/env python3
"""Convert tested development topology to a same-host HTTPS test release."""
import json
import ipaddress
import os
import pathlib
import re
import subprocess
import sys

release = pathlib.Path(sys.argv[1]).resolve()
public_ip = sys.argv[2]
if ipaddress.ip_address(public_ip).version != 4:
    raise ValueError('IPv4 test target required')
root = pathlib.Path(os.environ.get('PJ_DEPLOY_ROOT', '/opt/pj'))
commit = (release / 'source-commit.txt').read_text().strip()
if not re.fullmatch('[0-9a-f]{40}', commit):
    raise ValueError('Invalid commit')
config = json.loads(subprocess.check_output([
    'docker', 'compose', '--project-name', 'pj-test', '--env-file',
    str(root / 'shared/runtime.env'), '-f', str(release / 'infra/compose.yaml'),
    'config', '--format', 'json'], text=True))
expected_services = {'postgres', 'mailpit', 'reservation', 'approval', 'maintenance', 'web'}
if set(config['services']) != expected_services:
    raise ValueError('Topology changed: review deployment adapter')
if config['networks']['backend'].get('internal') is not True:
    raise ValueError('Backend network must remain internal')
image_ids = {}
for service, settings in config['services'].items():
    if service in {'postgres', 'reservation', 'approval', 'maintenance'} and set(settings['networks']) != {'backend'}:
        raise ValueError('Internal services must remain on the backend network only')
    is_app = service in {'reservation', 'approval', 'maintenance', 'web'}
    image = f'pj-ci-{service}:' + ('tested' if is_app else 'dependency')
    inspected = json.loads(subprocess.check_output(['docker', 'image', 'inspect', image], text=True))[0]
    if is_app and (inspected['Config'].get('Labels') or {}).get('org.opencontainers.image.revision') != commit:
        raise ValueError('Image revision does not match tested source')
    image_ids[service] = inspected['Id']
    settings.pop('build', None)
    settings['image'] = inspected['Id']
    settings['pull_policy'] = 'never'
    settings['restart'] = 'unless-stopped'
    settings['logging'] = {'driver': 'json-file', 'options': {'max-size': '10m', 'max-file': '3'}}
    settings['mem_limit'] = '1024m' if service in {'postgres', 'reservation', 'approval', 'maintenance'} else '128m'
    settings['cpus'] = 1.5 if is_app and service != 'web' else 1.0
    settings['security_opt'] = ['no-new-privileges:true']
    if service != 'web':
        # No public database, SMTP capture, backend or management ports.
        settings.pop('ports', None)
    else:
        settings['ports'] = [
            {'target': 80, 'published': '80', 'protocol': 'tcp'},
            {'target': 443, 'published': '443', 'protocol': 'tcp'}]
        settings.setdefault('volumes', []).extend([
            {'type': 'bind', 'source': str(release / 'nginx-https.conf'), 'target': '/etc/nginx/conf.d/default.conf', 'read_only': True},
            {'type': 'bind', 'source': '/etc/letsencrypt', 'target': '/etc/letsencrypt', 'read_only': True},
            {'type': 'bind', 'source': '/var/lib/pj-acme', 'target': '/var/lib/pj-acme', 'read_only': True}])
        settings['healthcheck']['test'] = ['CMD-SHELL', 'wget -q -O /dev/null http://127.0.0.1/healthz']
config['name'] = 'pj-test'
config['volumes']['campus-db']['name'] = 'pj-test-campus-db'
original = (release / 'infra/nginx/default.conf').read_text()
if original.count('listen 80;') != 1:
    raise ValueError('Gateway topology changed')
tls = original.replace('listen 80;', f'''listen 443 ssl;
    ssl_certificate /etc/letsencrypt/live/{public_ip}/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/{public_ip}/privkey.pem;
    ssl_protocols TLSv1.2 TLSv1.3;''', 1)
http = '''server {
    listen 80;
    server_name _;
    server_tokens off;
    location = /healthz { access_log off; return 200 "ok"; }
    location /.well-known/acme-challenge/ { root /var/lib/pj-acme; }
    location / { return 308 https://$host$request_uri; }
}
'''
(release / 'nginx-https.conf').write_text(http + tls)
old_mask = os.umask(0o077)
try:
    (release / 'compose.json').write_text(json.dumps(config, indent=2) + '\n')
    (release / 'image-manifest.json').write_text(json.dumps({'commit': commit, 'images': image_ids}, indent=2) + '\n')
finally:
    os.umask(old_mask)
print('Prepared six pinned images for tested commit ' + commit)
