import contextlib
import io
import json
import os
import pathlib
import runpy
import stat
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

TOOLS = pathlib.Path(__file__).resolve().parents[1] / 'deploy'
COMMIT = 'a' * 40
SERVICES = ('postgres', 'mailpit', 'reservation', 'approval', 'maintenance', 'web')


@unittest.skipUnless(os.name == 'posix', 'Deployment credential permissions require Linux')
class RuntimeSecretsTests(unittest.TestCase):
    def run_initializer(self, root):
        env = dict(os.environ, PJ_DEPLOY_ROOT=str(root), PJ_PUBLIC_IP='192.0.2.10')
        return subprocess.run([sys.executable, str(TOOLS / 'init-runtime-env.py')], env=env,
                              text=True, capture_output=True, timeout=10)

    def test_existing_credentials_and_admin_are_preserved(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            first = self.run_initializer(root)
            self.assertEqual(first.returncode, 0, first.stderr)
            path = root / 'shared/runtime.env'
            original = path.read_bytes()
            values = dict(line.split('=', 1) for line in original.decode().splitlines())
            tokens = [value for key, value in values.items() if key not in
                      {'G5_BOOTSTRAP_ENABLED', 'G5_BOOTSTRAP_ACCOUNT', 'G5_BOOTSTRAP_PASSWORD', 'PUBLIC_BASE_URL'}]
            self.assertEqual(len(tokens), len(set(tokens)))
            self.assertTrue(all(len(value) == 64 for value in tokens))
            self.assertTrue(all(value not in first.stdout for value in tokens))
            # Simulate an operator's password/configuration change before a later release.
            changed = original.replace(b'G5_BOOTSTRAP_ENABLED=true', b'G5_BOOTSTRAP_ENABLED=false')
            path.write_bytes(changed)
            second = self.run_initializer(root)
            self.assertEqual(second.returncode, 0, second.stderr)
            self.assertEqual(path.read_bytes(), changed)
            if os.name == 'posix':
                self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)

    def test_partial_recovery_does_not_generate_replacement_database_secrets(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            (root/'shared').mkdir()
            (root/'shared/initial-admin.txt').write_text('existing-private-credential')
            result = self.run_initializer(root)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((root/'shared/runtime.env').exists())


class RuntimeComposeTests(unittest.TestCase):
    def prepare(self, root, *, wrong_revision=False, backend_internal=True, extra_service=False):
        release = root / 'release'
        (release/'infra/nginx').mkdir(parents=True)
        (release/'source-commit.txt').write_text(COMMIT+'\n')
        (release/'infra/nginx/default.conf').write_text('server { listen 80; location / { return 200; } }')
        config = {'services': {}, 'networks': {'backend': {'internal': backend_internal}, 'frontend': {}},
                  'volumes': {'campus-db': {}}}
        for service in SERVICES:
            config['services'][service] = {
                'build': {'context': 'ignored-source'}, 'image': 'mutable:tag',
                'ports': [{'published': '9999', 'target': 9999}],
                'networks': {'backend': {}}, 'environment': {'TEST': 'fixture-only'},
                'healthcheck': {'test': ['CMD', 'true']}}
        if extra_service:
            config['services']['unreviewed'] = {}
        def output(command, **kwargs):
            if command[1] == 'compose':
                return json.dumps(config)
            service = command[-1].split(':')[0][len('pj-ci-'):]
            labels = {'org.opencontainers.image.revision': 'b'*40 if wrong_revision else COMMIT}
            return json.dumps([{'Id': 'sha256:' + service.ljust(64, '0'), 'Config': {'Labels': labels}}])
        with patch.dict(os.environ, {'PJ_DEPLOY_ROOT': str(root)}), patch.object(sys, 'argv',
                ['prepare-compose.py', str(release), '192.0.2.10']), patch('subprocess.check_output', side_effect=output), contextlib.redirect_stdout(io.StringIO()):
            runpy.run_path(str(TOOLS/'prepare-compose.py'), run_name='__main__')
        return release, json.loads((release/'compose.json').read_text())

    def test_only_gateway_is_public_and_all_images_are_fixed(self):
        with tempfile.TemporaryDirectory() as folder:
            release, config = self.prepare(pathlib.Path(folder))
            for name, service in config['services'].items():
                self.assertNotIn('build', service)
                self.assertEqual(service['pull_policy'], 'never')
                self.assertTrue(service['image'].startswith('sha256:'))
                self.assertIn('mem_limit', service)
                self.assertEqual(service['logging']['options']['max-file'], '3')
                if name != 'web': self.assertNotIn('ports', service)
            self.assertEqual({port['published'] for port in config['services']['web']['ports']}, {'80', '443'})
            self.assertEqual(config['volumes']['campus-db']['name'], 'pj-test-campus-db')
            tls = (release/'nginx-https.conf').read_text()
            self.assertIn('listen 443 ssl', tls)
            self.assertIn('TLSv1.2 TLSv1.3', tls)
            self.assertIn('/.well-known/acme-challenge/', tls)

    def test_mismatched_revision_is_blocked(self):
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(ValueError):
            self.prepare(pathlib.Path(folder), wrong_revision=True)

    def test_unreviewed_service_topology_is_blocked(self):
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(ValueError):
            self.prepare(pathlib.Path(folder), extra_service=True)

    def test_backend_network_cannot_become_public(self):
        with tempfile.TemporaryDirectory() as folder, self.assertRaises(ValueError):
            self.prepare(pathlib.Path(folder), backend_internal=False)
