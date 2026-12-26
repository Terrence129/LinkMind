-- Changes in either direction survive an unblock. Only a collaboration between
-- these two people depends on this edge. Group chat remains a human facility.
CREATE TABLE im_pair_epoch (
    lo uuid NOT NULL REFERENCES user_account, hi uuid NOT NULL REFERENCES user_account,
    revision bigint NOT NULL CHECK (revision>0), PRIMARY KEY (lo,hi), CHECK (lo<hi)
);
CREATE INDEX im_pair_reverse ON im_pair_epoch(hi,lo);
-- A pre-upgrade grant may predate an unblock, even if the two accounts
-- are friends again. Only rotate edges without proof of uninterrupted authority.
-- Do not carry queued Work inputs over this boundary or mint new subscriptions.
LOCK TABLE im_contact, im_agent_grant, im_work_subscription IN SHARE ROW EXCLUSIVE MODE;
WITH earliest AS (
    SELECT owner,min(granted_at) AS granted FROM im_agent_grant GROUP BY owner
)
INSERT INTO im_pair_epoch
SELECT DISTINCT least(c.owner,c.peer),greatest(c.owner,c.peer),1
FROM im_contact c LEFT JOIN earliest a ON a.owner=c.owner LEFT JOIN earliest b ON b.owner=c.peer
WHERE c.blocked OR c.updated_at>=least(a.granted,b.granted);
UPDATE im_work_subscription s SET stopped_at=clock_timestamp()
FROM im_delegation d JOIN im_pair_epoch e
    ON (e.lo,e.hi)=(least(d.initiator,d.peer),greatest(d.initiator,d.peer))
WHERE s.task_id=d.id AND s.stopped_at IS NULL;
CREATE FUNCTION im_pair_revision(a uuid,b uuid) RETURNS bigint
LANGUAGE sql STABLE STRICT AS $$
    SELECT coalesce((SELECT revision FROM im_pair_epoch WHERE lo=least(a,b) AND hi=greatest(a,b)),0)
$$;
CREATE FUNCTION im_pair_blocked(a uuid,b uuid) RETURNS boolean
LANGUAGE sql STABLE STRICT AS $$
    SELECT EXISTS (SELECT FROM im_contact c WHERE c.blocked AND
        ((c.owner=a AND c.peer=b) OR (c.owner=b AND c.peer=a)))
$$;
-- For a fixed principal and room, both terms only increase. The room epoch
-- independently fences membership. Self lookups retain the owner's raw grant.
CREATE FUNCTION im_effective_grant(viewer uuid,principal uuid,raw_version bigint) RETURNS bigint
LANGUAGE sql STABLE STRICT AS $$
    SELECT raw_version+im_pair_revision(viewer,principal)
$$;
CREATE FUNCTION im_audience_revision(room uuid,principal uuid) RETURNS bigint
LANGUAGE sql STABLE STRICT AS $$
    SELECT coalesce(sum(e.revision),0)::bigint FROM im_pair_epoch e
    JOIN im_member m ON m.room_id=room AND m.owner=CASE WHEN e.lo=principal THEN e.hi ELSE e.lo END
    WHERE e.lo=principal OR e.hi=principal
$$;
-- Match ImMapper.lockPair. Never wait for an edge while already holding a room:
-- contact changes take the edge first, then the direct room.
CREATE FUNCTION im_try_lock_pair(a uuid,b uuid) RETURNS boolean
LANGUAGE sql VOLATILE STRICT AS $$
    SELECT a=b OR pg_try_advisory_xact_lock_shared(hashtextextended(least(a,b)::text||':'||greatest(a,b)::text,170))
$$;

ALTER TABLE im_address ADD COLUMN audience_revision bigint;
UPDATE im_address SET state='CANCELED' WHERE state IN ('QUEUED','RUNNING');
CREATE FUNCTION im_pair_changed() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.blocked IS NOT DISTINCT FROM coalesce(OLD.blocked,false) THEN RETURN NEW; END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended(least(NEW.owner,NEW.peer)::text||':'||
        greatest(NEW.owner,NEW.peer)::text,170));
    INSERT INTO im_pair_epoch VALUES (least(NEW.owner,NEW.peer),greatest(NEW.owner,NEW.peer),1)
        ON CONFLICT (lo,hi) DO UPDATE SET revision=im_pair_epoch.revision+1;
    UPDATE im_address a SET state='CANCELED'
    FROM im_message m JOIN im_member p ON p.room_id=m.room_id
    WHERE a.message_id=m.id AND a.state IN ('QUEUED','RUNNING')
      AND ((a.agent_owner=NEW.owner AND p.owner=NEW.peer) OR (a.agent_owner=NEW.peer AND p.owner=NEW.owner));
    RETURN NEW;
END $$;
CREATE TRIGGER im_advance_pair AFTER INSERT OR UPDATE OF blocked ON im_contact
    FOR EACH ROW EXECUTE FUNCTION im_pair_changed();

-- A reference is content, not consent. Only an explicit, version-checked
-- addressee can launch a model. The response will be visible to the entire room.
CREATE OR REPLACE FUNCTION im_address_agent() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE target uuid := (NEW.body->>'agentOwner')::uuid;
BEGIN
    IF target IS NULL THEN RETURN NEW; END IF;
    INSERT INTO im_address(message_id,agent_owner,grant_version,membership_epoch,generation,audience_revision)
    SELECT NEW.id,g.owner,g.version,r.membership_epoch,coalesce(p.generation,1),im_audience_revision(r.id,g.owner)
    FROM im_agent_grant g JOIN im_room r ON r.id=g.room_id
    LEFT JOIN assistant_preferences p ON p.owner_id=g.owner::text
    WHERE g.room_id=NEW.room_id AND g.owner=target AND g.mode='ACTIVE'
      AND NOT coalesce(p.paused OR p.deleted,false) AND NEW.seq>=g.from_seq;
    RETURN NEW;
END $$;
ALTER VIEW im_current_address RENAME TO im_address_candidate;
CREATE VIEW im_current_address AS
SELECT c.* FROM im_address_candidate c JOIN im_address a USING(message_id)
WHERE a.audience_revision=im_audience_revision(c.room_id,c.agent_owner)
  AND NOT EXISTS (SELECT FROM im_member m WHERE m.room_id=c.room_id AND im_pair_blocked(c.agent_owner,m.owner));

-- An old cloud draft remains readable but has unknown recipients. It can only
-- acquire a new audience after a versioned confirmation by this member.
ALTER TABLE im_member ADD COLUMN draft_epoch bigint CHECK (draft_epoch>0);
ALTER TABLE im_attachment ADD COLUMN staged_room uuid,
    ADD COLUMN staged_epoch bigint CHECK (staged_epoch>0),
    ADD COLUMN generated boolean NOT NULL DEFAULT false,
    ADD CHECK ((staged_room IS NULL)=(staged_epoch IS NULL));
