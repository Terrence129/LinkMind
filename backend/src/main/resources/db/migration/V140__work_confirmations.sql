-- Each explicit agreement belongs to a stable channel identity and the original
-- subscription grant. Removing a subscription must never shrink the required set.
ALTER TABLE work_trigger_policy
    ADD COLUMN event_only boolean NOT NULL DEFAULT false,
    ADD COLUMN remind_if_missing boolean NOT NULL DEFAULT false,
    ADD COLUMN confirmation_instance uuid,
    ADD COLUMN confirmation_started timestamptz,
    ADD CHECK ((confirmation_instance IS NOT NULL OR event_only)=(confirmation_started IS NOT NULL)),
    ADD CHECK (NOT remind_if_missing OR confirmation_instance IS NOT NULL);

-- Old delegations never specified individual members. Preserve that distinction,
-- but require evidence for positive findings based solely on incoming messages.
UPDATE work_trigger_policy p SET event_only=true,confirmation_started=clock_timestamp()
WHERE NOT p.web AND NOT EXISTS (SELECT FROM work_read_grant g WHERE g.work_id=p.work_id)
  AND EXISTS (SELECT FROM channel_subscription s WHERE s.work_id=p.work_id AND s.bound_version IS NOT NULL);

CREATE TABLE work_confirmation_member (
    work_id uuid NOT NULL REFERENCES work_trigger_policy(work_id) ON DELETE CASCADE,
    conversation_id uuid NOT NULL,
    sender_id text NOT NULL CHECK (length(sender_id) BETWEEN 1 AND 256),
    history_id uuid NOT NULL,
    PRIMARY KEY(work_id,conversation_id,sender_id)
);

CREATE FUNCTION work_required_members(job uuid) RETURNS jsonb LANGUAGE sql STABLE AS $$
    SELECT coalesce(jsonb_agg(jsonb_build_object('thread',m.conversation_id,'senderId',m.sender_id)
                  ORDER BY m.conversation_id,m.sender_id),'[]')
    FROM work_confirmation_member m WHERE m.work_id=job
$$;

-- Missing-record drafts have no positive event for the missing person. Historical
-- reads depend on the original full-coverage grants, independently of expiry or
-- subsequent calendar edits. A new subscription cannot revive an older report.
CREATE OR REPLACE FUNCTION work_confirmation_sources_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN EXISTS (SELECT FROM work_confirmation_member m WHERE m.work_id=job)
       AND NOT EXISTS (SELECT FROM work_confirmation_member m WHERE m.work_id=job AND NOT EXISTS (
            SELECT FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
            JOIN channel_resource h ON h.conversation_id=s.conversation_id AND h.owner_id=w.owner_id
            JOIN channel_route c ON c.id=h.connection_id AND c.account_id=s.account_id AND c.owner_id=h.owner_id
            WHERE s.work_id=job AND s.history_id=m.history_id AND s.conversation_id=m.conversation_id
              AND c.version=s.bound_version AND c.enabled AND h.available
              AND (h.observe_all OR (h.kind='direct' AND c.receive_replies))
              AND NOT EXISTS(SELECT FROM channel_owner_link o WHERE o.connection_id=c.id AND o.thread_id=h.thread_id)));
END $$;

CREATE OR REPLACE FUNCTION work_sources_current(job uuid) RETURNS boolean LANGUAGE plpgsql STABLE AS $$
BEGIN
    RETURN work_instruction_current(job) AND work_scope_current(job)
       AND NOT EXISTS (SELECT FROM work_confirmation_member m WHERE m.work_id=job AND NOT EXISTS (
            SELECT FROM channel_subscription s WHERE s.work_id=job AND s.history_id=m.history_id
               AND s.conversation_id=m.conversation_id AND s.bound_version IS NOT NULL AND s.reply_scope IS NULL));
END $$;

-- Timer ticks and manual inspections check the same outstanding obligation. An edit
-- or a successful confirmation opens a new instance. Late and replayed messages
-- retain their old identity and cannot satisfy the new instance.
ALTER TABLE delegated_work_input ADD COLUMN confirmation_instance uuid,
    ADD COLUMN channel_sent_at timestamptz;
ALTER TABLE work_check_note ADD COLUMN confirmation_instance uuid,
    DROP CONSTRAINT work_check_note_condition_check,
    ADD CHECK (condition IN ('MATCH','CLEAR','UNKNOWN','MISSING'));
CREATE OR REPLACE VIEW work_valid_check AS
SELECT n.* FROM work_check_note n JOIN work_schedule s ON s.work_id=n.work_id AND s.revision=n.revision
JOIN work_trigger_policy p ON p.work_id=n.work_id AND p.confirmation_instance IS NOT DISTINCT FROM n.confirmation_instance
WHERE work_inputs_current(n.turn_id) AND channel_reply_memory_current(n.turn_id)
  AND (n.condition<>'MISSING' OR work_confirmation_sources_current(n.work_id))
  AND NOT EXISTS (SELECT FROM jsonb_array_elements(n.basis) b JOIN work_stale_channel_input stale
       ON stale.work_id=n.work_id AND stale.source_id=b->>'eventId');

CREATE INDEX work_notified_facts ON work_check_note USING gin(basis jsonb_path_ops)
    WHERE condition='MATCH' AND notified AND basis<>'[]'::jsonb;

CREATE FUNCTION reset_work_confirmation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE work_trigger_policy
    SET confirmation_instance=CASE WHEN confirmation_instance IS NOT NULL THEN gen_random_uuid() END,
        confirmation_started=clock_timestamp()
    WHERE work_id=NEW.work_id AND confirmation_started IS NOT NULL;
    RETURN NEW;
END $$;
CREATE TRIGGER work_confirmation_revision AFTER UPDATE OF revision ON work_schedule
    FOR EACH ROW WHEN (OLD.revision IS DISTINCT FROM NEW.revision) EXECUTE FUNCTION reset_work_confirmation();

CREATE OR REPLACE FUNCTION stamp_work_event_revision() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    started timestamptz;
BEGIN
    SELECT s.revision,p.confirmation_instance,p.confirmation_started
    INTO NEW.trigger_revision,NEW.confirmation_instance,started
    FROM work_schedule s LEFT JOIN work_trigger_policy p ON p.work_id=s.work_id WHERE s.work_id=NEW.work_id;
    -- sentAt is an adapter timestamp generated by ChannelInbox, never message text.
    IF NEW.source='channel' AND started IS NOT NULL THEN
        NEW.channel_sent_at := (NEW.text::jsonb->>'sentAt')::timestamptz;
    END IF;
    RETURN NEW;
END $$;

-- The model judges meaning. These joins establish who spoke, where, and whether
-- this exact worker actually saw the message under the current source authority.
CREATE FUNCTION work_check_evidence(job uuid, facts jsonb, finding text, finishing boolean,
                                    plan bigint, instance uuid)
RETURNS boolean LANGUAGE plpgsql STABLE SET join_collapse_limit=1 SET from_collapse_limit=1 AS $$
DECLARE
    p work_trigger_policy;
    current_plan bigint;
    claiming boolean := finding='MATCH' OR finishing;
    supplied integer := jsonb_array_length(facts);
    valid integer;
    members integer;
BEGIN
    SELECT * INTO p FROM work_trigger_policy WHERE work_id=job;
    IF NOT FOUND OR NOT work_sources_current(job) THEN RETURN false; END IF;
    SELECT revision INTO current_plan FROM work_schedule WHERE work_id=job;
    IF NOT FOUND OR (plan IS NOT NULL AND plan<>current_plan) THEN RETURN false; END IF;
    IF instance IS DISTINCT FROM p.confirmation_instance THEN RETURN false; END IF;
    IF instance IS NOT NULL AND (plan IS NULL OR (finishing AND finding<>'MATCH')) THEN RETURN false; END IF;
    IF finding='MISSING' AND (NOT p.remind_if_missing OR finishing) THEN RETURN false; END IF;
    IF supplied=0 THEN RETURN NOT claiming OR (instance IS NULL AND NOT p.event_only); END IF;

    SELECT count(DISTINCT e.id),count(DISTINCT (r.conversation_id,r.sender_id)) FILTER (WHERE r.work_id IS NOT NULL)
      INTO valid,members
    FROM jsonb_array_elements(facts) b
    JOIN delegated_work_input i ON i.work_id=job AND i.source='channel' AND i.source_id=b->>'eventId'
    JOIN conversation_message m ON m.id=i.message_id AND m.model_step IS NOT NULL
    JOIN channel_event e ON e.id=(b->>'eventId')::uuid AND e.sender_verified AND e.sender_id=b->>'senderId'
    JOIN channel_resource h ON h.owner_id=e.owner_id AND h.connection_id=e.connection_id AND h.thread_id=e.thread_id
    LEFT JOIN work_confirmation_member r ON r.work_id=job AND r.conversation_id=h.conversation_id AND r.sender_id=e.sender_id
    WHERE i.trigger_revision=current_plan AND i.confirmation_instance IS NOT DISTINCT FROM instance
      AND (p.confirmation_started IS NULL OR i.channel_sent_at>p.confirmation_started)
      AND work_event_readable(job,e.id)
      AND NOT EXISTS (SELECT FROM work_stale_channel_input stale
                      WHERE stale.work_id=job AND stale.source_id=i.source_id);
    IF valid<>supplied THEN RETURN false; END IF;
    IF instance IS NULL THEN
        -- A generic event finding may have no registered actors. Its verified
        -- evidence still cannot be spent twice within one assignment.
        RETURN NOT claiming OR NOT EXISTS (
            SELECT FROM jsonb_array_elements(facts) b JOIN work_check_note n
              ON n.work_id=job AND n.condition='MATCH' AND n.notified AND n.basis<>'[]'::jsonb
                 AND n.basis @> jsonb_build_array(b));
    END IF;
    RETURN members=supplied AND (NOT claiming OR
            members=(SELECT count(*) FROM work_confirmation_member WHERE work_id=job));
END $$;

-- A deadline can justify a private draft about missing *records*, never a claim
-- about what happened while offline. Count original arrivals independently of the
-- submitted basis. Partial coverage and manual, missed or replayed slots fail closed.
CREATE INDEX work_round_inputs ON delegated_work_input(work_id,confirmation_instance)
    WHERE source='channel' AND confirmation_instance IS NOT NULL;
CREATE FUNCTION work_missing_at_deadline(job uuid,run uuid) RETURNS boolean LANGUAGE plpgsql STABLE
    SET join_collapse_limit=1 SET from_collapse_limit=1 AS $$
DECLARE
    instance uuid;
BEGIN
    SELECT p.confirmation_instance INTO instance
    FROM work_trigger_policy p JOIN delegated_work w ON w.id=p.work_id
    JOIN work_schedule s ON s.work_id=p.work_id
    JOIN delegated_work_input i ON i.work_id=p.work_id AND i.turn_id=run AND i.source='schedule'
    JOIN conversation_message m ON m.id=i.message_id AND m.turn_id=run AND m.model_step IS NOT NULL
    JOIN work_schedule_run r ON r.work_id=p.work_id AND r.id=CASE WHEN i.source='schedule' THEN i.source_id::uuid END AND r.revision=s.revision
    WHERE p.work_id=job AND p.remind_if_missing AND p.confirmation_instance=i.confirmation_instance
      AND w.destination_kind='OWNER_WEB' AND w.state='ACTIVE' AND w.worker_id=m.conversation_id
      AND NOT s.paused AND r.outcome='TRIGGERED' AND r.scheduled_for>=p.confirmation_started
      AND r.scheduled_for<=r.recorded_at AND r.scheduled_for<=statement_timestamp();
    IF NOT FOUND OR NOT work_sources_current(job) THEN RETURN false; END IF;

    IF NOT work_confirmation_sources_current(job) THEN RETURN false; END IF;

    RETURN EXISTS (SELECT FROM work_confirmation_member a WHERE a.work_id=job AND NOT EXISTS (
        SELECT FROM delegated_work_input i JOIN channel_event e ON e.id=CASE WHEN i.source='channel' THEN i.source_id::uuid END
        JOIN channel_resource h ON h.connection_id=e.connection_id AND h.thread_id=e.thread_id AND h.owner_id=e.owner_id
        WHERE i.work_id=job AND i.source='channel' AND i.confirmation_instance=instance
          AND h.conversation_id=a.conversation_id AND e.sender_id=a.sender_id))
      AND NOT EXISTS (SELECT FROM delegated_work_input i WHERE i.work_id=job AND i.source='channel'
          AND i.confirmation_instance=instance AND (NOT work_event_readable(job,i.source_id::uuid)
              OR EXISTS(SELECT FROM work_stale_channel_input stale WHERE stale.work_id=job AND stale.source_id=i.source_id)));
END $$;
