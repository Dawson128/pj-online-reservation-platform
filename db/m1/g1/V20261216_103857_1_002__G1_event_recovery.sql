-- Start an event retry's recovery budget at the first verified G6 intake after failure.
ALTER TABLE g1_operation ADD COLUMN recovered_at timestamptz;
CREATE INDEX g1_event_recovery ON g1_operation(recovered_at)
    WHERE category='OTHER' AND status IN ('RUNNING','RETRY_WAIT');
