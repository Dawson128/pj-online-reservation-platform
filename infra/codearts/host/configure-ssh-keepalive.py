#!/usr/bin/env python3
"""Keep long CodeArts download sessions alive without changing SSH access policy."""
import argparse
import datetime
import json
import os
import pathlib
import stat
import subprocess
import tempfile

EXPECTED = {'clientaliveinterval': '60', 'clientalivecountmax': '3'}
CONTENT = ('# Managed by campus CodeArts host setup.\n'
           'ClientAliveInterval 60\nClientAliveCountMax 3\n').encode()


def command(arguments):
    return subprocess.run(arguments, check=True, capture_output=True, text=True)


def settings(config, sshd, run):
    output = run([sshd, '-T', '-f', str(config)]).stdout
    return dict(line.split(' ', 1) for line in output.splitlines() if ' ' in line)


def atomic_write(path, content):
    descriptor, temporary = tempfile.mkstemp(prefix='.pj-keepalive-', dir=path.parent)
    try:
        with os.fdopen(descriptor, 'wb') as stream:
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.chmod(temporary, 0o600)
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def configure(config, managed, backups, *, apply=False,
              sshd='/usr/sbin/sshd', run=command, reload_service=None):
    config, managed, backups = map(pathlib.Path, (config, managed, backups))
    if config.is_symlink() or managed.is_symlink() or managed.parent.is_symlink():
        raise ValueError('SSH configuration paths must not be symbolic links')
    if not config.is_file() or not managed.parent.is_dir():
        raise ValueError('Expected existing SSH configuration and include directory')
    parent_stat = managed.parent.stat()
    if parent_stat.st_uid != os.geteuid() or stat.S_IMODE(parent_stat.st_mode) & 0o022:
        raise ValueError('SSH include directory must be owned by the operator and not writable by others')
    run([sshd, '-t', '-f', str(config)])
    before = settings(config, sshd, run)
    report = {'before': {name: before.get(name) for name in EXPECTED},
              'after': None, 'changed': False, 'reloaded': False}
    if all(before.get(name) == value for name, value in EXPECTED.items()):
        report['after'] = report['before'].copy()
        return report
    if not apply:
        raise ValueError('CodeArts SSH keepalive is not ready; run this host setup with --apply')
    if reload_service is None:
        raise ValueError('An explicit SSH service reload action is required')
    original = managed.read_bytes() if managed.exists() else None
    if original is not None and not original.startswith(CONTENT.splitlines()[0]):
        raise ValueError('Refusing to overwrite an unrecognized SSH include')
    if backups.is_symlink():
        raise ValueError('Backup directory must not be a symbolic link')
    backups.mkdir(parents=True, exist_ok=True, mode=0o700)
    backups.chmod(0o700)
    if original is not None:
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime('%Y%m%dT%H%M%S%fZ')
        atomic_write(backups / ('keepalive-before-' + stamp + '.conf'), original)
    # Test a complete candidate before changing the include used by new logins.
    descriptor, candidate = tempfile.mkstemp(prefix='.pj-keepalive-check-', dir=config.parent)
    try:
        with os.fdopen(descriptor, 'wb') as stream:
            stream.write(CONTENT + ('Include "' + str(config) + '"\n').encode())
        run([sshd, '-t', '-f', candidate])
    finally:
        os.unlink(candidate)
    touched = False
    reload_attempted = False
    try:
        atomic_write(managed, CONTENT)
        touched = True
        run([sshd, '-t', '-f', str(config)])
        after = settings(config, sshd, run)
        if any(after.get(name) != value for name, value in EXPECTED.items()):
            raise ValueError('SSH include was not effective; check Include ordering and Match blocks')
        if {k: v for k, v in before.items() if k not in EXPECTED} != {
                k: v for k, v in after.items() if k not in EXPECTED}:
            raise ValueError('An unrelated SSH setting changed; refusing to reload')
        reload_attempted = True
        reload_service()
        report.update(after={name: after[name] for name in EXPECTED},
                      changed=True, reloaded=True)
        return report
    except Exception:
        if touched:
            if original is None:
                managed.unlink()
            else:
                atomic_write(managed, original)
            run([sshd, '-t', '-f', str(config)])
            if reload_attempted:
                reload_service()
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--check', action='store_true', help='Read-only readiness check (default)')
    mode.add_argument('--apply', action='store_true', help='Configure and reload SSH on the test host')
    arguments = parser.parse_args()
    if os.name != 'posix' or os.geteuid() != 0:
        raise SystemExit('Run as root on the reviewed Ubuntu deployment host')
    result = configure('/etc/ssh/sshd_config',
                       '/etc/ssh/sshd_config.d/00-00-pj-codearts-keepalive.conf',
                       '/var/backups/pj-codearts-ssh', apply=arguments.apply,
                       reload_service=lambda: command(['systemctl', 'reload', 'ssh']))
    print(json.dumps(result, indent=2))


if __name__ == '__main__':
    main()
