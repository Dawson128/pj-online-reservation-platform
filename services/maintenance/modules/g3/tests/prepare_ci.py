#!/usr/bin/env python3
"""Use the established isolated-cluster bootstrap, then add a separate G3 persistence DB."""
import json
import os
from pathlib import Path
import runpy
import subprocess

ROOT=Path(__file__).resolve().parents[5]
if os.environ.get('GITHUB_ACTIONS')!='true' or os.environ.get('G3_PREPARE_CI_DATABASES')!='1':
    raise SystemExit('Explicit disposable G3 CI job required')
os.environ['G2_PREPARE_CI_DATABASES']='1'
runpy.run_path(str(ROOT/'services/approval/modules/g2/tests/prepare_ci.py'),run_name='__main__')
private=Path(os.environ['RUNNER_TEMP'])/'g2-private'
credentials=json.loads((private/'postgres-credentials.json').read_text())
subprocess.run(['psql','-X','-v','ON_ERROR_STOP=1','-d','postgres','-c',
    'create database pj_g3_repository_ci owner migrate_m3'],check=True,capture_output=True)
subprocess.run(['psql','-X','-v','ON_ERROR_STOP=1','-d','pj_g3_repository_ci','-c',
    'revoke create on schema public from public; revoke all on database pj_g3_repository_ci from public;'],check=True,capture_output=True)
with open(os.environ['GITHUB_ENV'],'a') as stream:
    port=os.environ.get('PGPORT','5432')
    stream.write(f'G3_IT_DATABASE_URL=jdbc:postgresql://127.0.0.1:{port}/pj_g3_repository_ci\n')
    stream.write('G3_IT_USERNAME=migrate_m3\nG3_IT_PASSWORD='+credentials['MIGRATE_M3_PASSWORD']+'\n')
print('Prepared separate G3 persistence and real-service databases; private credentials are not evidence artifacts')
