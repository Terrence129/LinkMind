-- One recurring assignment per worker. A one-shot work_alarm may coexist.
CREATE TABLE work_schedule (
    work_id uuid PRIMARY KEY REFERENCES delegated_work(id) ON DELETE CASCADE,
    revision bigint NOT NULL DEFAULT 1,
    day_mask integer NOT NULL CHECK (day_mask BETWEEN 1 AND 127),
    local_time text NOT NULL,
    zone text NOT NULL,
    next_at timestamptz NOT NULL
);
CREATE INDEX work_schedule_due ON work_schedule(next_at, work_id);

-- Keep missed, busy and skipped checks visible even when no worker input was created.
CREATE TABLE work_schedule_run (
    id uuid PRIMARY KEY,
    work_id uuid NOT NULL REFERENCES work_schedule(work_id) ON DELETE CASCADE,
    revision bigint NOT NULL,
    scheduled_for timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    outcome text NOT NULL CHECK (outcome IN ('TRIGGERED','MANUAL','MISSED','BUSY','QUESTION','SKIPPED'))
);
CREATE UNIQUE INDEX work_schedule_slot ON work_schedule_run(work_id,revision,scheduled_for)
    WHERE outcome <> 'MANUAL';
CREATE INDEX work_schedule_latest ON work_schedule_run(work_id, recorded_at DESC);
