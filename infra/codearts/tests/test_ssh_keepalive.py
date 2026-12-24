import importlib.util
import os
import pathlib
import shutil
import subprocess
import tempfile
import unittest

SOURCE = pathlib.Path(__file__).resolve().parents[1] / 'host/configure-ssh-keepalive.py'
spec = importlib.util.spec_from_file_location('keepalive', SOURCE)
keepalive = importlib.util.module_from_spec(spec)
spec.loader.exec_module(keepalive)


@unittest.skipUnless(os.name == 'posix', 'Real OpenSSH configuration checks require Linux')
class KeepaliveTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.sshd = shutil.which('sshd') or '/usr/sbin/sshd'
        if not pathlib.Path(cls.sshd).is_file():
            raise RuntimeError('Install openssh-server to run the real SSH configuration tests')

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.addCleanup(self.folder.cleanup)
        self.root = pathlib.Path(self.folder.name)
        include = self.root / 'sshd_config.d'
        include.mkdir(mode=0o700)
        self.managed = include / '00-00-pj-codearts-keepalive.conf'
        self.config = self.root / 'sshd_config'
        key = self.root / 'test-host-key'
        subprocess.run(['ssh-keygen', '-q', '-t', 'ed25519', '-N', '', '-f', str(key)], check=True)
        self.config.write_text(f'Include {include}/*.conf\nHostKey {key}\n'
                               'PasswordAuthentication no\nPermitRootLogin prohibit-password\n'
                               'ClientAliveInterval 0\nClientAliveCountMax 3\n')
        self.original = self.config.read_bytes()
        self.reloads = []

    def apply(self, **extra):
        return keepalive.configure(self.config, self.managed, self.root / 'backups',
                                   apply=True, sshd=self.sshd,
                                   reload_service=lambda: self.reloads.append('reload'), **extra)

    def test_read_only_check_rejects_missing_keepalive_without_mutation(self):
        with self.assertRaisesRegex(ValueError, 'not ready'):
            keepalive.configure(self.config, self.managed, self.root / 'backups', sshd=self.sshd)
        self.assertFalse(self.managed.exists())
        self.assertFalse((self.root / 'backups').exists())
        self.assertEqual(self.config.read_bytes(), self.original)

    def test_real_openssh_accepts_keepalive_and_preserves_all_other_settings(self):
        before = keepalive.settings(self.config, self.sshd, keepalive.command)
        result = self.apply()
        after = keepalive.settings(self.config, self.sshd, keepalive.command)
        self.assertEqual(result['after'], keepalive.EXPECTED)
        self.assertEqual({k: v for k, v in before.items() if k not in keepalive.EXPECTED},
                         {k: v for k, v in after.items() if k not in keepalive.EXPECTED})
        self.assertEqual(self.config.read_bytes(), self.original)
        self.assertEqual(self.reloads, ['reload'])
        self.assertEqual(self.managed.stat().st_mode & 0o777, 0o600)
        self.assertEqual(self.apply()['changed'], False)
        self.assertEqual(self.reloads, ['reload'])

    def test_unrecognized_existing_include_is_preserved(self):
        content = b'# Owned by an administrator\nClientAliveInterval 0\n'
        self.managed.write_bytes(content)
        with self.assertRaisesRegex(ValueError, 'unrecognized'):
            self.apply()
        self.assertEqual(self.managed.read_bytes(), content)
        self.assertEqual(self.reloads, [])

    def test_symlink_is_rejected_without_touching_target(self):
        target = self.root / 'unrelated.conf'
        target.write_bytes(b'ClientAliveInterval 0\n')
        self.managed.symlink_to(target)
        with self.assertRaisesRegex(ValueError, 'symbolic'):
            self.apply()
        self.assertEqual(target.read_bytes(), b'ClientAliveInterval 0\n')
        self.assertEqual(self.reloads, [])

    def test_writable_include_directory_is_rejected(self):
        self.managed.parent.chmod(0o777)
        with self.assertRaisesRegex(ValueError, 'not writable'):
            self.apply()
        self.assertFalse(self.managed.exists())

    def test_ineffective_include_rolls_back_without_reload(self):
        self.config.write_text(self.original.decode().replace('Include ', '# Include '))
        with self.assertRaisesRegex(ValueError, 'not effective'):
            self.apply()
        self.assertFalse(self.managed.exists())
        self.assertEqual(self.reloads, [])

    def test_reload_failure_restores_original_effective_configuration(self):
        original = keepalive.CONTENT.splitlines()[0] + b'\nClientAliveInterval 0\n'
        self.managed.write_bytes(original)
        calls = []
        def reload():
            calls.append('reload')
            if len(calls) == 1:
                raise RuntimeError('Synthetic reload failure')
        with self.assertRaisesRegex(RuntimeError, 'Synthetic reload'):
            keepalive.configure(self.config, self.managed, self.root / 'backups', apply=True,
                                sshd=self.sshd, reload_service=reload)
        self.assertEqual(self.managed.read_bytes(), original)
        self.assertEqual(keepalive.settings(self.config, self.sshd, keepalive.command)['clientaliveinterval'], '0')
        self.assertEqual(calls, ['reload', 'reload'])
        self.assertEqual(len(list((self.root / 'backups').glob('*.conf'))), 1)

    def test_unrelated_effective_setting_change_is_rolled_back(self):
        def altered(arguments):
            result = keepalive.command(arguments)
            if '-T' in arguments and self.managed.exists():
                result.stdout = result.stdout.replace('passwordauthentication no', 'passwordauthentication yes')
            return result
        with self.assertRaisesRegex(ValueError, 'unrelated'):
            self.apply(run=altered)
        self.assertFalse(self.managed.exists())
        self.assertEqual(self.reloads, [])
