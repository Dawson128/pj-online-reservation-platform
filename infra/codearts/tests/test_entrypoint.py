import hashlib
import io
import os
import pathlib
import shutil
import subprocess
import tarfile
import tempfile
import unittest

TOOLS = pathlib.Path(__file__).resolve().parents[1] / 'deploy'
COMMIT = 'a' * 40


@unittest.skipUnless(os.name == 'posix' and shutil.which('flock'), 'Real Linux deployment lock required')
class EntrypointTests(unittest.TestCase):
    def setup_artifact(self, root, tampered=False):
        artifact = root/'incoming/build-123/pj-build.tar.gz'
        artifact.parent.mkdir(parents=True)
        payload = {'source-commit.txt': COMMIT.encode()+b'\n', 'runtime-images.tar': b'fixture-image',
                   'web/index.html': b'<html>', 'infra/compose.yaml': b'services: {}',
                   'infra/postgres/001-roles.sh': b'fixture', 'infra/nginx/default.conf': b'fixture',
                   'infra/codearts/deploy/release.sh': b'''set -eu
test "$PJ_DEPLOY_LOCK_FD" = 9
flock --nonblock 9
if flock --nonblock "$PJ_DEPLOY_ROOT/shared/deploy.lock" true; then exit 99; fi
printf '%s' "$1" > "$PJ_DEPLOY_ROOT/versioned-release-ran"
'''}
        entries = {'codearts-output/'+name: value for name, value in payload.items()}
        manifest = ''.join(hashlib.sha256(value).hexdigest()+'  '+name+'\n' for name,value in entries.items())
        entries['codearts-output/SHA256SUMS'] = manifest.encode()
        if tampered: entries['codearts-output/runtime-images.tar'] = b'modified-after-manifest'
        with tarfile.open(artifact, 'w:gz') as output:
            for name, value in entries.items():
                info = tarfile.TarInfo(name); info.size = len(value)
                output.addfile(info, io.BytesIO(value))
        return artifact

    def run_entrypoint(self, root, artifact, **extra):
        env = dict(os.environ, PJ_DEPLOY_ROOT=str(root), PJ_DEPLOY_LOCK_TIMEOUT='1', **extra)
        return subprocess.run(['bash', str(TOOLS/'deploy.sh'), str(artifact)], env=env,
                              capture_output=True, text=True, timeout=15)

    def test_verified_versioned_script_runs_with_lock_and_immutable_snapshot(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            artifact = self.setup_artifact(root)
            result = self.run_entrypoint(root, artifact)
            self.assertEqual(result.returncode, 0, result.stderr)
            snapshot = pathlib.Path((root/'versioned-release-ran').read_text())
            self.assertNotEqual(snapshot, artifact)
            self.assertIn('.snapshots', snapshot.parts)
            self.assertEqual(snapshot.read_bytes(), artifact.read_bytes())

    def test_tampered_artifact_never_executes_release_code(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            result = self.run_entrypoint(root, self.setup_artifact(root, tampered=True))
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((root/'versioned-release-ran').exists())

    def test_associated_source_mismatch_never_executes(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            result = self.run_entrypoint(root, self.setup_artifact(root), PJ_EXPECTED_COMMIT='b'*40)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((root/'versioned-release-ran').exists())

    def test_artifact_digest_mismatch_never_executes(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            result = self.run_entrypoint(root, self.setup_artifact(root), PJ_EXPECTED_SHA256='0'*64)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((root/'versioned-release-ran').exists())

    def test_previous_incomplete_release_blocks_new_deployment(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            (root/'shared').mkdir()
            (root/'shared/deployment-in-progress').write_text('previous-release-needs-review')
            result = self.run_entrypoint(root, self.setup_artifact(root))
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((root/'versioned-release-ran').exists())

    def test_concurrent_deployment_waits_instead_of_entering_critical_section(self):
        import fcntl
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            artifact = self.setup_artifact(root)
            (root/'shared').mkdir()
            with (root/'shared/deploy.lock').open('w') as lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                result = self.run_entrypoint(root, artifact)
                self.assertNotEqual(result.returncode, 0)
                self.assertFalse((root/'versioned-release-ran').exists())
            self.assertEqual(self.run_entrypoint(root, artifact).returncode, 0)
