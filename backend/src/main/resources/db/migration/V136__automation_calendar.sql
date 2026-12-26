-- One indexed next instant covers the union of this assignment's clock rules.
-- V82 rows keep their original wall-clock fields, including saved one-day moves.
ALTER TABLE work_schedule
    ALTER COLUMN day_mask DROP NOT NULL,
    ALTER COLUMN local_time DROP NOT NULL,
    ALTER COLUMN next_at DROP NOT NULL,
    ADD COLUMN calendar jsonb NOT NULL DEFAULT '{"triggers":[],"moves":[]}'::jsonb,
    ADD COLUMN paused boolean NOT NULL DEFAULT false,
    ADD CHECK ((day_mask IS NULL) = (local_time IS NULL)),
    ADD CHECK (jsonb_typeof(calendar->'triggers')='array' AND jsonb_array_length(calendar->'triggers')<=8
        AND jsonb_typeof(calendar->'moves')='array' AND jsonb_array_length(calendar->'moves')<=64
        AND (day_mask IS NULL OR jsonb_array_length(calendar->'triggers')=0));

ALTER TABLE work_schedule_run DROP CONSTRAINT work_schedule_run_outcome_check,
    ADD CHECK (outcome IN ('TRIGGERED','MANUAL','RECHECK','MISSED','BUSY','QUESTION','SKIPPED','NO_ACCESS','MUTED',
                           'TOO_CLOSE','BACKOFF','BUDGET'));
ALTER TABLE work_alarm ADD COLUMN outcome text CHECK(outcome IN ('MISSED','NO_ACCESS','CANCELLED','RECHECK'));

CREATE INDEX work_alarm_recent ON work_alarm(work_id,due_at DESC) WHERE outcome IS NOT NULL;
CREATE INDEX work_events_recent ON delegated_work_input(work_id,created_at DESC)
    WHERE source NOT IN ('human','schedule','reading');
CREATE INDEX work_input_turn ON delegated_work_input(turn_id,work_id) WHERE turn_id IS NOT NULL;
CREATE INDEX work_dispatched_slots ON work_schedule_run(work_id,scheduled_for DESC) WHERE outcome='TRIGGERED';
CREATE INDEX work_rechecked_slots ON work_schedule_run(work_id,recorded_at DESC) WHERE outcome='RECHECK';
CREATE INDEX active_work_turn ON delegated_work(last_turn_id) WHERE state='ACTIVE';

-- Discovery walks a bounded keyset in chronological order even when many times coincide.
DROP INDEX work_schedule_due;
CREATE INDEX work_schedule_due ON work_schedule(next_at,work_id) WHERE NOT paused AND next_at IS NOT NULL;
DROP INDEX work_alarm_due;
CREATE INDEX work_alarm_due ON work_alarm(due_at,work_id) WHERE NOT consumed;
CREATE INDEX finance_followup_expiration ON finance_followup(expires_at,owner_id) WHERE ended_at IS NULL;
CREATE INDEX work_notice_pending ON conversation_notice(owner_id)
    WHERE state IN ('REVIEW','QUESTION','RUNNING','READY')
       OR (state IS DISTINCT FROM returned_state AND (
            (work_id IS NOT NULL AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','DRAFT','ASSESS','SKIPPED'))
         OR (work_id IS NULL AND composition->>'reportToOrigin'='true'
             AND state IN ('ACCEPTED','FAILED','UNKNOWN','CANCELLED','SKIPPED'))));
