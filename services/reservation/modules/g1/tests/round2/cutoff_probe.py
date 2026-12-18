"""Browser-only boundary checks, reusing the full two-width check-in flow in a temporary copy."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here/'fixtures'))
from clock_lab import at, clock, sql, tz, datetime, timedelta

source = here/'fixtures/ui_full.cjs'
print('cutoff probe', hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), flush=True)
print('source', hashlib.sha256(source.read_bytes()).hexdigest(), flush=True)
check = """      await p.clock.setFixedTime(next+900000)
      await expect(btn(p,'确认签到')).toBeDisabled()"""
enhanced = check + """
      await p.clock.setFixedTime(next+899999)
      await expect(btn(p,'确认签到')).toBeEnabled()
      await p.clock.setFixedTime(next+900001)
      await expect(btn(p,'确认签到')).toBeDisabled()
      console.log('CHECK deadline',width,'0 disabled -1 enabled +1 disabled')"""
text = source.read_text()
assert text.count(check) == 1
clock()
try:
    sql("""create function m1.transaction_timestamp() returns timestamptz
            language sql stable as $$ select m1.statement_timestamp() $$""")
    instant = (datetime.now(tz) + timedelta(days=1)).replace(hour=8, minute=50, second=0, microsecond=0)
    at(instant)
    with tempfile.TemporaryDirectory() as folder:
        probe = Path(folder)/source.name
        probe.write_text(text.replace(check, enhanced))
        subprocess.run(['node', str(probe), 'checkin'], check=True, timeout=150,
                       env={**os.environ, 'G1_UI_AT':instant.isoformat()})
finally:
    at(datetime.now(tz), moving=True)
    sql('drop function if exists m1.transaction_timestamp()')
print('PASS UI-29')
