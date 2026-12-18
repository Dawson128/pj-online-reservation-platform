"""Run from the repo root with two disposable, same-revision demo.sql + due.sql stacks.
Use G1_E2E_ORIGIN (primary), G1_UI_SECOND_ORIGIN (independent 390px correction),
G1_REAL_E2E=1 and the same isolated credentials as flow.py. Dispose of both DBs
after this batch. No code, password, session or idempotency key is logged.
"""
from clock_lab import at, clock, sql, tz, wait
from datetime import datetime, timedelta
from hashlib import sha256
from pathlib import Path
import os
import re
import subprocess

here = Path(__file__).resolve().parent
primary = os.environ['G1_E2E_ORIGIN']
second = os.environ['G1_UI_SECOND_ORIGIN']
assert primary != second
assert all(re.fullmatch(r'https://127\.0\.0\.1:[0-9]+', url) for url in (primary, second))
assert int(primary.rsplit(':', 1)[1]) == int(os.environ['G1_TEST_M1_PORT']) - 8
assert 'G1_UI_AT' not in os.environ


def run(script, *args, **extra):
    print('RUN', script, *args, flush=True)
    subprocess.run(['node', str(here / script), *args], check=True, timeout=150, env={**os.environ, **extra})


def main():
    for file in sorted(here.glob('ui_full*')):
        if file.is_file():
            print(file.name, sha256(file.read_bytes()).hexdigest(), flush=True)
    wait(lambda: sql("select count(*) from m1.violation") == '5', 75, 'due.sql settlement')
    # Separate instances ensure the second correction starts from an unrelated violation.
    run('ui_full_reviews.cjs', '1280')
    run('ui_full_reviews.cjs', '390', G1_E2E_ORIGIN=second)
    print('PASS UI-28', flush=True)
    run('ui_full_reviews.cjs', 'scoped')
    run('ui_full_search.cjs', 'recovery', 'rebook', 'rules')
    timed_cases()


def timed_cases():
    clock()
    try:
        # StatisticsController uses transaction_timestamp() for its day boundary.
        sql("""create function m1.transaction_timestamp() returns timestamptz
            language sql stable as $$ select m1.statement_timestamp() $$""")
        instant = (datetime.now(tz) + timedelta(days=1)).replace(hour=8, minute=50, second=0, microsecond=0)
        at(instant)
        assert sql("""set search_path=m1,pg_catalog;
            select clock_timestamp()=transaction_timestamp() and clock_timestamp()=statement_timestamp()""") == 't'
        run('ui_full.cjs', 'checkin', G1_UI_AT=instant.isoformat())
        run('ui_full_midnight.cjs')
    finally:
        at(datetime.now(tz), moving=True)
        sql('drop function if exists m1.transaction_timestamp()')
        assert sql('set search_path=m1,pg_catalog; select abs(extract(epoch from clock_timestamp()-pg_catalog.clock_timestamp()))<2') == 't'
        print('CHECK business clock restored', flush=True)


if __name__ == '__main__':
    main()
