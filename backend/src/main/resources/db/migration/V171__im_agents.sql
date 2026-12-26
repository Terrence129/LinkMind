-- A room grant belongs to one account's agent. Revocation is monotone, even across re-joins.
CREATE TABLE im_agent_grant (
    room_id uuid NOT NULL REFERENCES im_room, owner uuid NOT NULL REFERENCES user_account,
    mode text NOT NULL CHECK (mode IN ('REQUESTED','ACTIVE','OFF')),
    media boolean NOT NULL, from_seq bigint NOT NULL CHECK (from_seq > 0),
    version bigint NOT NULL CHECK (version > 0),
    PRIMARY KEY(room_id,owner)
);
CREATE INDEX im_granted_rooms ON im_agent_grant(owner,room_id) WHERE mode='ACTIVE';

-- Never copy the text of an IM message into a tool receipt. Retain the exact source ids instead.
CREATE TABLE im_agent_read (
    operation_id uuid PRIMARY KEY REFERENCES conversation_tool_call(operation_id) ON DELETE CASCADE,
    room_id uuid NOT NULL, owner uuid NOT NULL, grant_version bigint NOT NULL,
    messages uuid[] NOT NULL, tasks jsonb NOT NULL,
    FOREIGN KEY(room_id,owner) REFERENCES im_agent_grant
);
CREATE TABLE im_agent_draft (
    id uuid PRIMARY KEY, room_id uuid NOT NULL, owner uuid NOT NULL, grant_version bigint NOT NULL,
    epoch bigint NOT NULL, turn_id uuid NOT NULL REFERENCES conversation_turn,
    text text NOT NULL, attachment_id uuid, command jsonb NOT NULL,
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp()+interval '30 minutes',
    FOREIGN KEY(room_id,owner) REFERENCES im_agent_grant
);
CREATE INDEX im_agent_drafts ON im_agent_draft(room_id,owner);
CREATE INDEX im_agent_draft_expiry ON im_agent_draft(expires_at);

-- Task-scoped ACL. A group room does not imply access to other pairs' collaborations.
CREATE TABLE im_delegation (
    id uuid PRIMARY KEY, episode uuid NOT NULL DEFAULT gen_random_uuid(), room_id uuid NOT NULL, initiator uuid NOT NULL, peer uuid NOT NULL,
    request_hash text NOT NULL, goal text NOT NULL, scope text NOT NULL,
    version bigint NOT NULL CHECK(version>0), state text NOT NULL CHECK (state IN
        ('SUBMITTED','WORKING','INPUT_REQUIRED','COMPLETED','CANCELED','EXPIRED','REJECTED','FAILED')),
    progress text, result text, start_at timestamptz, end_at timestamptz,
    initiator_confirmed boolean NOT NULL DEFAULT false, peer_confirmed boolean NOT NULL DEFAULT false,
    expires_at timestamptz NOT NULL, updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    actor uuid, action text NOT NULL,
    FOREIGN KEY(room_id,initiator) REFERENCES im_agent_grant,
    FOREIGN KEY(room_id,peer) REFERENCES im_agent_grant,
    CHECK(initiator<>peer AND (actor IS NULL OR actor IN (initiator,peer))),
    CHECK((start_at IS NULL)=(end_at IS NULL) AND start_at<end_at),
    CHECK((state='COMPLETED')=(initiator_confirmed AND peer_confirmed))
);
CREATE INDEX im_active_sent ON im_delegation(initiator) WHERE state IN ('SUBMITTED','WORKING','INPUT_REQUIRED');
CREATE INDEX im_active_received ON im_delegation(peer) WHERE state IN ('SUBMITTED','WORKING','INPUT_REQUIRED');
CREATE INDEX im_pair_tasks ON im_delegation(room_id,initiator,updated_at DESC);
CREATE INDEX im_received_tasks ON im_delegation(room_id,peer,updated_at DESC);
CREATE INDEX im_pending_tasks ON im_delegation(least(expires_at,start_at)) WHERE state IN ('SUBMITTED','WORKING','INPUT_REQUIRED');
-- One-shot user-provided free intervals. Not calendar access, not shared task material.
CREATE TABLE im_free_window (
    task_id uuid NOT NULL REFERENCES im_delegation, owner uuid NOT NULL REFERENCES user_account,
    minutes int NOT NULL CHECK(minutes BETWEEN 1 AND 1440), windows jsonb NOT NULL,
    PRIMARY KEY(task_id,owner)
);
-- Transactional, content-free handoff. Version, not notification delivery order, identifies the change.
CREATE TABLE im_delegation_event (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(), task_id uuid NOT NULL REFERENCES im_delegation, episode uuid NOT NULL,
    version bigint NOT NULL, actor uuid, action text NOT NULL, state text NOT NULL,
    at timestamptz NOT NULL DEFAULT clock_timestamp(), confirmed_by uuid[] NOT NULL,
    start_at timestamptz, end_at timestamptz, UNIQUE(task_id,version)
);
CREATE FUNCTION im_task_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO im_delegation_event(task_id,episode,version,actor,action,state,confirmed_by,start_at,end_at)
    VALUES(NEW.id,NEW.episode,NEW.version,NEW.actor,NEW.action,NEW.state,array_remove(ARRAY[
        CASE WHEN NEW.initiator_confirmed THEN NEW.initiator END,
        CASE WHEN NEW.peer_confirmed THEN NEW.peer END],NULL),NEW.start_at,NEW.end_at);
    IF NEW.action NOT IN ('AVAILABILITY','PROGRESS') OR NEW.state<>'WORKING' THEN
        DELETE FROM im_free_window WHERE task_id=NEW.id;
    END IF;
    PERFORM pg_notify('linkmind_im',NEW.initiator::text);
    PERFORM pg_notify('linkmind_im',NEW.peer::text);
    RETURN NEW;
END $$;
CREATE TRIGGER im_task_changed AFTER INSERT OR UPDATE ON im_delegation FOR EACH ROW EXECUTE FUNCTION im_task_event();

-- The same room row serializes a membership change, a task transition and an approved send.
CREATE FUNCTION im_agent_access_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP='UPDATE' AND OLD.mode='ACTIVE' THEN
        DELETE FROM im_agent_draft WHERE room_id=NEW.room_id AND owner=NEW.owner;
        UPDATE im_delegation SET state='CANCELED', action='REVOKED', actor=NULL, version=version+1,
            progress='助手授权已变更，提议已作废', result=NULL, initiator_confirmed=false, peer_confirmed=false,
            updated_at=clock_timestamp()
        WHERE room_id=NEW.room_id AND NEW.owner IN (initiator,peer) AND state IN ('SUBMITTED','WORKING','INPUT_REQUIRED');
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER im_grant_changed AFTER UPDATE ON im_agent_grant FOR EACH ROW EXECUTE FUNCTION im_agent_access_changed();
CREATE FUNCTION im_agent_audience_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE im_agent_grant SET mode='OFF',media=false,version=version+1 WHERE room_id=NEW.id AND mode<>'OFF';
    RETURN NEW;
END $$;
CREATE TRIGGER im_grants_reset AFTER UPDATE OF membership_epoch ON im_room FOR EACH ROW
    WHEN (NEW.membership_epoch<>OLD.membership_epoch) EXECUTE FUNCTION im_agent_audience_changed();
CREATE FUNCTION im_agent_disabled() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE im_agent_grant SET mode='OFF',media=false,version=version+1 WHERE owner=NEW.id AND mode<>'OFF';
    RETURN NEW;
END $$;
CREATE TRIGGER im_account_disabled AFTER UPDATE OF enabled ON user_account FOR EACH ROW
    WHEN (NOT NEW.enabled AND OLD.enabled) EXECUTE FUNCTION im_agent_disabled();

-- A pause ends previous grants. Resuming never dispatches work admitted during an earlier generation.
CREATE FUNCTION im_agent_paused() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE im_agent_grant SET mode='OFF',media=false,version=version+1 WHERE owner::text=NEW.owner_id AND mode<>'OFF';
    RETURN NEW;
END $$;
CREATE TRIGGER im_assistant_paused AFTER INSERT OR UPDATE OF paused,deleted ON assistant_preferences
    FOR EACH ROW WHEN (NEW.paused OR NEW.deleted) EXECUTE FUNCTION im_agent_paused();

CREATE VIEW im_agent_stale_read AS
SELECT r.operation_id
FROM im_agent_read r JOIN im_agent_grant g USING (room_id,owner)
WHERE g.version<>r.grant_version OR g.mode<>'ACTIVE'
   OR EXISTS (SELECT FROM im_message m WHERE m.id=ANY(r.messages) AND m.recalled_at IS NOT NULL)
   OR EXISTS (SELECT FROM jsonb_each_text(r.tasks) t JOIN im_delegation d ON d.id=t.key::uuid
       WHERE d.version<>t.value::bigint OR (d.state IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
           AND least(d.expires_at,d.start_at)<=clock_timestamp()));
