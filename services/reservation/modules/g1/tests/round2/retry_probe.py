"""Compare real delivery attempts independently of each GET's error correlation ID."""
from hashlib import sha256
from pathlib import Path
import sys
from uuid import UUID

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here/'fixtures'))
import mail_full_retry as suite

read_details = suite.details


def stable_details(*args, **kwargs):
    record = read_details(*args, **kwargs)
    for attempt in record['attempts']['items']:
        error = attempt['error']
        if error is not None:
            assert error['code'] == 'DEPENDENCY_UNAVAILABLE'
            UUID(error.pop('traceId'))
    return record


if __name__ == '__main__':
    print('retry probe', sha256(Path(__file__).read_bytes()).hexdigest())
    print('mail_full_retry.py', sha256(Path(suite.__file__).read_bytes()).hexdigest())
    suite.details = stable_details
    suite.main()
