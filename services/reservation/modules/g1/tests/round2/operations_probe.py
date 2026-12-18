"""Drain the separately audited L04-02 denial before seeding L04-03 counters."""
from pathlib import Path
from hashlib import sha256
import sys

here = Path(__file__).resolve().parent
sys.path.insert(0, str(here/'fixtures'))
import api_matrix_operations as suite

original = suite.passed


def after_denial(tag):
    original(tag)
    if tag != 'L04-02':
        return
    # The request just refused now emits a real ROOM outbox event.
    # Do not change the expected (1,1,1) for the isolated synthetic sample.
    def delivered():
        return suite.sql("""select o.event_id from m1.g1_outbox o
            where o.payload#>>'{audit,action}'='G4-P16a'
            and o.payload#>>'{audit,errorCode}'='NOT_FOUND'
            and o.room_id is not null and o.delivered_at is not null
            and exists (select 1 from m1.g1_operation p where p.id=o.aggregate_id and p.status='BLOCKED'
                        and p.room_id=o.room_id)
            and not exists(select 1 from m1.g1_outbox where delivered_at is null)""")
    event = suite.wait(delivered, 60, 'scoped denial delivered')
    print('CHECK room denial delivered before metrics', suite.UUID(event), flush=True)


if __name__ == '__main__':
    print('operations probe', sha256(Path(__file__).read_bytes()).hexdigest())
    suite.passed = after_denial
    suite.main()
