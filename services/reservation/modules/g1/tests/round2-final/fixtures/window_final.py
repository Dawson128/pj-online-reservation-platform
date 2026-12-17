"""W01-W10 browser regression. Dedicated demo.sql + due.sql stack; no other writers.

Run with the same environment/PYTHONPATH as round2/fixtures/ui_full_run.py.
Business-clock DDL is confined to the disposable test schema. No product code changes.
"""
from clock_lab import clock, at, sql, tz
from datetime import datetime, timedelta
from pathlib import Path
from hashlib import sha256
import os
import re
import subprocess


def main():
    origin = os.environ['G1_E2E_ORIGIN']
    assert re.fullmatch(r'https://127\.0\.0\.1:[0-9]+', origin)
    assert int(origin.rsplit(':', 1)[1]) == int(os.environ['G1_TEST_M1_PORT']) - 8
    assert 'G1_UI_AT' not in os.environ
    here = Path(__file__).resolve().parent
    for name in ('window_final.py', 'window_final.cjs', 'window_bridge.py'):
        print(name, sha256((here/name).read_bytes()).hexdigest(), flush=True)
    clock()
    try:
        start = (datetime.now(tz)+timedelta(days=2)).replace(hour=9, minute=0, second=0, microsecond=0)
        at(start-timedelta(hours=1))
        subprocess.run(['node', str(here/'window_final.cjs')], check=True, timeout=600,
                       env={**os.environ, 'G1_WINDOW_START': start.isoformat()})
    finally:
        at(datetime.now(tz), moving=True)
        assert sql('set search_path=m1,pg_catalog; select abs(extract(epoch from clock_timestamp()-pg_catalog.clock_timestamp()))<2') == 't'
        print('CHECK W business clock restored', flush=True)


if __name__ == '__main__':
    main()
