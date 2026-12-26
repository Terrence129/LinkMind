-- One human action can address one participating agent. Plain text, cards and forwarded
-- messages never carry authority. A direct reply only addresses an agent in its current grant.
CREATE TABLE im_address (
    message_id uuid PRIMARY KEY REFERENCES im_message,
    agent_owner uuid NOT NULL REFERENCES user_account,
    grant_version bigint NOT NULL,
    membership_epoch bigint NOT NULL,
    generation bigint NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    state text NOT NULL DEFAULT 'QUEUED' CHECK (state IN ('QUEUED','RUNNING','SENT','UNAVAILABLE','CANCELED','FAILED')),
    turn_id uuid UNIQUE REFERENCES conversation_turn,
    response_id uuid UNIQUE REFERENCES im_message
);
CREATE INDEX im_address_pending ON im_address(created_at) WHERE state IN ('QUEUED','RUNNING');

CREATE FUNCTION im_address_agent() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    target uuid := (NEW.body->>'agentOwner')::uuid;
    parent_seq bigint;
BEGIN
    IF target IS NULL THEN
        SELECT owner,seq INTO target,parent_seq FROM im_message
        WHERE id=NEW.reply_id AND sender_kind='AGENT' AND recalled_at IS NULL AND room_id=NEW.room_id;
    END IF;
    IF target IS NULL THEN RETURN NEW; END IF;
    INSERT INTO im_address(message_id,agent_owner,grant_version,membership_epoch,generation)
    SELECT NEW.id,g.owner,g.version,r.membership_epoch,coalesce(p.generation,1)
    FROM im_agent_grant g JOIN im_room r ON r.id=g.room_id
    LEFT JOIN assistant_preferences p ON p.owner_id=g.owner::text
    WHERE g.room_id=NEW.room_id AND g.owner=target AND g.mode='ACTIVE'
      AND NOT coalesce(p.paused OR p.deleted,false) AND coalesce(parent_seq, NEW.seq)>=g.from_seq
      AND NOT EXISTS (SELECT FROM im_contact b WHERE b.blocked AND
          (b.owner=target AND b.peer=NEW.owner OR b.owner=NEW.owner AND b.peer=target));
    RETURN NEW;
END $$;
CREATE TRIGGER im_directed AFTER INSERT ON im_message FOR EACH ROW
    WHEN (NEW.sender_kind='HUMAN' AND (NEW.reply_id IS NOT NULL OR NEW.body->>'agentOwner' IS NOT NULL))
    EXECUTE FUNCTION im_address_agent();

CREATE VIEW im_current_address AS
SELECT a.*,m.room_id,m.owner AS sender,g.media,m.kind,m.body,g.from_seq,m.reply_id
FROM im_address a JOIN im_message m ON m.id=a.message_id
JOIN im_agent_grant g ON g.room_id=m.room_id AND g.owner=a.agent_owner AND g.mode='ACTIVE'
JOIN im_room r ON r.id=m.room_id AND a.membership_epoch=r.membership_epoch
JOIN im_member p ON p.room_id=r.id AND p.owner=g.owner
JOIN user_account u ON u.id=g.owner AND u.enabled
JOIN user_account s ON s.id=m.owner AND s.enabled
LEFT JOIN assistant_preferences pref ON pref.owner_id=g.owner::text
WHERE a.state IN ('QUEUED','RUNNING') AND m.recalled_at IS NULL
  AND g.version=a.grant_version AND m.seq>=greatest(g.from_seq,p.first_seq)
  AND NOT coalesce(pref.deleted OR pref.paused,false) AND a.generation=coalesce(pref.generation,1)
  AND a.created_at>clock_timestamp()-interval '10 minutes'
  AND NOT EXISTS(SELECT FROM im_contact b WHERE b.blocked AND
          (b.owner=g.owner AND b.peer=m.owner OR b.owner=m.owner AND b.peer=g.owner))
  AND NOT EXISTS(SELECT FROM im_message parent WHERE parent.id=m.reply_id AND parent.recalled_at IS NOT NULL);

CREATE FUNCTION im_address_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('linkmind_im',NEW.agent_owner::text);
    PERFORM pg_notify('linkmind_im',owner::text) FROM im_message WHERE id=NEW.message_id;
    RETURN NEW;
END $$;
CREATE TRIGGER im_address_state AFTER UPDATE OF state ON im_address FOR EACH ROW
    WHEN (OLD.state<>NEW.state) EXECUTE FUNCTION im_address_changed();
