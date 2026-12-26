-- A task belongs to the two membership periods in which it was submitted.
-- The message stream advances on removal and invitation, so first_seq is never reused.
CREATE TABLE im_delegation_member (
    task_id uuid NOT NULL REFERENCES im_delegation ON DELETE CASCADE,
    owner uuid NOT NULL REFERENCES user_account,
    first_seq bigint NOT NULL,
    selection_version bigint NOT NULL DEFAULT 0,
    PRIMARY KEY(task_id,owner)
);

-- Pre-upgrade tasks have no membership proof. A founder (first_seq=1) never left.
-- An open task also proves uninterrupted membership because any change cancels it.
-- Do not assign ambiguous closed history to a later join.
INSERT INTO im_delegation_member(task_id,owner,first_seq)
SELECT d.id,m.owner,m.first_seq
FROM im_delegation d JOIN im_member m ON m.room_id=d.room_id AND m.owner IN (d.initiator,d.peer)
WHERE m.first_seq=1 OR d.state IN ('SUBMITTED','WORKING','INPUT_REQUIRED');

CREATE VIEW im_task_access AS
SELECT p.task_id,p.owner,p.selection_version,g.version AS grant_version
FROM im_delegation_member p
JOIN im_delegation d ON d.id=p.task_id AND p.owner IN (d.initiator,d.peer)
JOIN im_member m ON m.room_id=d.room_id AND m.owner=p.owner AND m.first_seq=p.first_seq
JOIN im_agent_grant g ON g.room_id=d.room_id AND g.owner=p.owner;

-- Stamp verified scope in the same transaction as the event. Never infer old event proofs.
ALTER TABLE im_delegation_event
    ADD COLUMN membership_epoch bigint,
    ADD COLUMN initiator_grant_version bigint,
    ADD COLUMN peer_grant_version bigint;

CREATE FUNCTION im_delegation_scope() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.version=1 THEN
        INSERT INTO im_delegation_member(task_id,owner,first_seq)
        SELECT d.id,m.owner,m.first_seq FROM im_delegation d
        JOIN im_member m ON m.room_id=d.room_id AND m.owner IN (d.initiator,d.peer)
        WHERE d.id=NEW.task_id;
        IF (SELECT count(*) FROM im_delegation_member WHERE task_id=NEW.task_id)<>2 THEN
            RAISE EXCEPTION 'Both participants must belong to the room';
        END IF;
    END IF;
    SELECT r.membership_epoch,a.version,b.version
    INTO NEW.membership_epoch,NEW.initiator_grant_version,NEW.peer_grant_version
    FROM im_delegation d JOIN im_room r ON r.id=d.room_id
    JOIN im_agent_grant a ON a.room_id=d.room_id AND a.owner=d.initiator
    JOIN im_agent_grant b ON b.room_id=d.room_id AND b.owner=d.peer
    WHERE d.id=NEW.task_id;
    RETURN NEW;
END $$;
CREATE TRIGGER im_event_scope BEFORE INSERT ON im_delegation_event
    FOR EACH ROW EXECUTE FUNCTION im_delegation_scope();

-- Reading agent cards establishes the grant versions behind later tool proposals.
-- Pre-upgrade transient reads lack that evidence, so a new read is required.
ALTER TABLE im_agent_read ADD COLUMN grants jsonb;
CREATE OR REPLACE VIEW im_agent_stale_read AS
SELECT r.operation_id
FROM im_agent_read r
WHERE r.grants IS NULL OR NOT EXISTS (
    SELECT FROM im_agent_grant g JOIN im_member m USING(room_id,owner)
    WHERE g.room_id=r.room_id AND g.owner=r.owner AND g.mode='ACTIVE' AND g.version=r.grant_version)

   OR EXISTS (SELECT FROM jsonb_each_text(r.grants) item
       WHERE NOT EXISTS (SELECT FROM im_agent_grant peer WHERE peer.room_id=r.room_id
           AND peer.owner=item.key::uuid AND peer.mode='ACTIVE' AND peer.version=item.value::bigint))
   OR EXISTS (SELECT FROM im_message m WHERE m.id=ANY(r.messages) AND m.recalled_at IS NOT NULL)
   OR EXISTS (SELECT FROM jsonb_each_text(r.tasks) t
       WHERE NOT EXISTS (SELECT FROM im_delegation d
           JOIN im_task_access a ON a.task_id=d.id AND a.owner=d.initiator
           JOIN im_task_access b ON b.task_id=d.id AND b.owner=d.peer
           WHERE d.id=t.key::uuid AND r.owner IN (d.initiator,d.peer) AND d.version=t.value::bigint
           AND (d.state NOT IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
               OR least(d.expires_at,d.start_at)>clock_timestamp())));

-- Existing Work authorization and grant checks remain mandatory at both delivery and dispatch.
CREATE OR REPLACE VIEW im_work_current AS
SELECT s.*, d.version AS task_version, d.room_id, d.state, d.action, d.episode
FROM im_work_subscription s
JOIN im_delegation d ON d.id=s.task_id AND s.owner IN (d.initiator,d.peer)
JOIN im_task_access a ON a.task_id=d.id AND a.owner=d.initiator
JOIN im_task_access b ON b.task_id=d.id AND b.owner=d.peer
JOIN im_agent_grant g ON g.owner=s.owner AND g.room_id=d.room_id
    AND g.mode='ACTIVE' AND g.version=s.grant_version
JOIN im_agent_grant p ON p.owner=CASE WHEN d.initiator=s.owner THEN d.peer ELSE d.initiator END
    AND p.room_id=d.room_id AND p.mode='ACTIVE' AND p.version=s.peer_grant_version
JOIN work_authorized w ON w.id=s.work_id AND w.owner_id=s.owner::text
WHERE s.stopped_at IS NULL AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL
  AND w.state IN ('WAITING','ACTIVE') AND d.action<>'REVOKED'
  AND (d.state NOT IN ('SUBMITTED','WORKING','INPUT_REQUIRED') OR least(d.expires_at,d.start_at)>clock_timestamp());
