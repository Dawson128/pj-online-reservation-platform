"""Full reminder run. Use this entry point for the 60 s SLA, not the short smoke timeout."""
from datetime import datetime, timedelta
from pathlib import Path
from hashlib import sha256
import sys
import os

sys.path.insert(0, str(Path(__file__).parent / 'fixtures'))
import notice_clock as suite


def measured(row, kind, words, addr, due):
    # Discovery starts before the due time. Only delivery relative to due counts.
    remaining = max(0.0, (due - datetime.now(suite.tz)).total_seconds() + 60)
    event = suite.wait(lambda: suite.event_for(row, kind), remaining, 'event ' + kind)
    received = suite.mail(event, addr, words)
    lag = (received - due).total_seconds()
    assert 0 <= lag <= 60, lag
    print(kind, 'trigger', due.isoformat(), 'received', received.isoformat(), 'seconds', lag, flush=True)
    return event


def controls():
    from unittest.mock import patch
    due = datetime.now(suite.tz) + timedelta(seconds=30)
    def discover(query, seconds, label):
        assert 89 <= seconds <= 90
        assert seconds > 30 + 7
        return 'simulated'
    with patch.object(suite, 'wait', discover), patch.object(suite, 'mail') as mailbox:
        for delay in (7, 60, 60.001):
            mailbox.return_value = due + timedelta(seconds=delay)
            try:
                measured({}, 'control', [], '', due)
            except AssertionError as error:
                if delay != 60.001 or error.args != (delay,):
                    raise
            else:
                assert delay <= 60
    print('CHECK window simulated +7 accepted +60 accepted +60.001 refused')


if __name__ == '__main__':
    print('window probe', sha256(Path(__file__).read_bytes()).hexdigest())
    controls()
    suite.elapsed = measured
    suite.clock()
    start = datetime.now(suite.tz) + timedelta(days=int(os.environ.get('OFFSET', '2')))
    suite.book_time(start.replace(hour=9, minute=0, second=0, microsecond=0))
