import hashlib
import importlib.util
import io
import pathlib
import tarfile
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('verifier', pathlib.Path(__file__).resolve().parents[1] / 'deploy/verify-bundle.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ArtifactBoundaryTests(unittest.TestCase):
    def make_bundle(self, folder, change=None):
        payload = {'source-commit.txt': b'a' * 40 + b'\n', 'runtime-images.tar': b'image archive',
                   'web/index.html': b'<html>', 'infra/compose.yaml': b'services: {}',
                   'infra/postgres/001-roles.sh': b'#!/bin/bash', 'infra/nginx/default.conf': b'server {}'}
        entries = {'codearts-output/' + key: value for key, value in payload.items()}
        manifest = ''.join(hashlib.sha256(value).hexdigest() + '  ' + name + '\n' for name, value in entries.items())
        entries['codearts-output/SHA256SUMS'] = manifest.encode()
        if change:
            change(entries)
        archive = pathlib.Path(folder) / 'bundle.tar.gz'
        with tarfile.open(archive, 'w:gz') as output:
            for name, data in entries.items():
                item = tarfile.TarInfo(name)
                if data is None:
                    item.type = tarfile.SYMTYPE
                    item.linkname = '/etc/passwd'
                    output.addfile(item)
                else:
                    item.size = len(data)
                    output.addfile(item, io.BytesIO(data))
        return archive

    def test_complete_release_extracts(self):
        with tempfile.TemporaryDirectory() as folder:
            destination = pathlib.Path(folder) / 'release'
            self.assertEqual(module.verify_extract(self.make_bundle(folder), destination), 'a' * 40)
            self.assertEqual((destination / 'web/index.html').read_bytes(), b'<html>')

    def rejects(self, change):
        with tempfile.TemporaryDirectory() as folder:
            destination = pathlib.Path(folder) / 'release'
            with self.assertRaises(ValueError):
                module.verify_extract(self.make_bundle(folder, change), destination)
            self.assertFalse(destination.exists())

    def test_tampered_payload(self):
        self.rejects(lambda entries: entries.update({'codearts-output/web/index.html': b'tampered'}))

    def test_omitted_manifest_file(self):
        self.rejects(lambda entries: entries.update({'codearts-output/extra.sh': b'not in manifest'}))

    def test_path_traversal(self):
        self.rejects(lambda entries: entries.update({'codearts-output/../../escape': b'bad'}))

    def test_symbolic_link(self):
        self.rejects(lambda entries: entries.update({'codearts-output/escape': None}))

    def test_absolute_path(self):
        self.rejects(lambda entries: entries.update({'/etc/example': b'bad'}))

    def test_noncanonical_alias_path(self):
        self.rejects(lambda entries: entries.update({'codearts-output/web/./index.html': b'bad'}))

    def test_backslash_path(self):
        self.rejects(lambda entries: entries.update({'codearts-output/web\\escape': b'bad'}))

    def test_incomplete_manifest(self):
        self.rejects(lambda entries: entries.update({'codearts-output/SHA256SUMS': b''}))


if __name__ == '__main__':
    unittest.main()
