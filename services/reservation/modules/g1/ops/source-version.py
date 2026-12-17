#!/usr/bin/env python3
"""Read-only local source fingerprint. Never asserts deployed revision."""
import hashlib
import json
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[5]
files = sorted(p for prefix in ('services/reservation/modules/g1', 'db/m1/g1')
               for p in (root / prefix).rglob('*')
               if p.is_file() and not p.is_symlink()
               and not {'target', '__pycache__'}.intersection(p.parts))
records = [{'path': p.relative_to(root).as_posix(),
            'sha256': hashlib.sha256(p.read_bytes()).hexdigest()} for p in files]
revision = subprocess.check_output(['git', '-C', str(root), 'rev-parse', 'HEAD'], text=True).strip()
print(json.dumps({'scope': 'local G1 source only; NOT deployed version', 'head': revision,
    'sourceFingerprint': hashlib.sha256(json.dumps(records, sort_keys=True).encode()).hexdigest(),
    'files': records, 'dependencies': {
        group: {'javaSources': len(list((root / path).rglob('*.java'))),
                'status': 'source-only inspection; runtime unverified'}
        for group, path in {'G2': 'services/approval/modules/g2',
                            'G3': 'services/maintenance/modules/g3'}.items()}}, indent=2))
