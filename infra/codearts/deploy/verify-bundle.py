#!/usr/bin/env python3
"""Extract only the complete, checksum-verified CodeArts build artifact."""
import hashlib
import pathlib
import re
import shutil
import sys
import tarfile


def verify_extract(archive, destination):
    destination = pathlib.Path(destination)
    if destination.exists():
        raise ValueError('Destination must be a new release directory')
    with tarfile.open(archive, 'r:gz') as bundle:
        members = bundle.getmembers()
        names = set()
        files = {}
        total = 0
        for item in members:
            path = pathlib.PurePosixPath(item.name)
            if (not item.name or not path.parts or path.is_absolute() or '..' in path.parts
                    or '\\' in item.name or path.parts[0] != 'codearts-output'
                    or str(path) != item.name.rstrip('/')
                    or (item.isfile() and len(path.parts) < 2)
                    or item.name in names or not (item.isfile() or item.isdir())):
                raise ValueError('Unsafe or duplicate archive member')
            names.add(item.name)
            if item.isfile():
                total += item.size
                files[item.name] = item
        if total > 12 * 1024**3 or len(members) > 20000:
            raise ValueError('Artifact exceeds release limits')
        parent = destination.parent
        while not parent.exists():
            parent = parent.parent
        if shutil.disk_usage(parent).free < total + 512 * 1024**2:
            raise ValueError('Insufficient free disk space for verified release')
        manifest_name = 'codearts-output/SHA256SUMS'
        manifest = files.get(manifest_name)
        if not manifest or manifest.size > 4 * 1024**2:
            raise ValueError('Missing or oversized checksum manifest')
        checksums = {}
        for line in bundle.extractfile(manifest).read().decode('utf8').splitlines():
            match = re.fullmatch(r'([0-9a-f]{64})  (codearts-output/.+)', line)
            if not match or match[2] in checksums:
                raise ValueError('Invalid checksum manifest')
            checksums[match[2]] = match[1]
        if set(checksums) != set(files) - {manifest_name}:
            raise ValueError('Checksum manifest must cover exactly every payload file')
        # Preserve physical archive order. Alphabetical manifest order can rewind
        # gzip for every small file after a large image archive (quadratic work).
        for name in files:
            if name == manifest_name:
                continue
            expected = checksums[name]
            digest = hashlib.sha256()
            with bundle.extractfile(files[name]) as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b''):
                    digest.update(block)
            if digest.hexdigest() != expected:
                raise ValueError('Payload checksum mismatch')
        commit_file = files.get('codearts-output/source-commit.txt')
        if not commit_file or commit_file.size > 100:
            raise ValueError('Missing source commit')
        commit = bundle.extractfile(commit_file).read().decode('ascii').strip()
        if not re.fullmatch(r'[0-9a-f]{40}', commit):
            raise ValueError('Invalid source commit')
        for required in ('runtime-images.tar', 'web/index.html', 'infra/compose.yaml',
                         'infra/postgres/001-roles.sh', 'infra/nginx/default.conf'):
            if 'codearts-output/' + required not in files:
                raise ValueError('Incomplete runtime artifact')
        destination.mkdir(mode=0o700, parents=True)
        # Never apply archive ownership, permissions, links or device nodes.
        for name, item in files.items():
            target = destination.joinpath(*pathlib.PurePosixPath(name).parts[1:])
            target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
            with bundle.extractfile(item) as source, target.open('xb') as output:
                for block in iter(lambda: source.read(1024 * 1024), b''):
                    output.write(block)
            target.chmod(0o600)
        return commit


if __name__ == '__main__':
    print(verify_extract(sys.argv[1], sys.argv[2]))
