-- Preserve the two raw grants from V177. An actor's effective peer version is
-- the other grant plus this revision. Do not infer evidence for old events.
ALTER TABLE im_delegation_event ADD COLUMN pair_revision bigint;
CREATE FUNCTION im_event_pair() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT im_pair_revision(d.initiator,d.peer) INTO STRICT NEW.pair_revision
    FROM im_delegation d WHERE d.id=NEW.task_id;
    RETURN NEW;
END $$;
CREATE TRIGGER im_event_pair_scope BEFORE INSERT ON im_delegation_event
    FOR EACH ROW EXECUTE FUNCTION im_event_pair();

-- Peer cards are already bound to effective grant versions. Message senders
-- need no agent grant. Record their distinct pair revisions in the read itself.
-- Only an outgoing whole-room MESSAGE needs an audience revision.
ALTER TABLE im_agent_read ADD COLUMN peers jsonb, ADD COLUMN audience_revision bigint;

CREATE VIEW im_agent_source_pairs AS
SELECT r.operation_id,r.owner,k.peer::uuid AS peer
FROM im_agent_read r CROSS JOIN LATERAL jsonb_object_keys(r.grants || r.peers) k(peer)
WHERE k.peer::uuid<>r.owner
UNION ALL
SELECT r.operation_id,r.owner,m.owner
FROM im_agent_read r JOIN im_member m ON m.room_id=r.room_id AND m.owner<>r.owner
WHERE r.audience_revision IS NOT NULL;

CREATE OR REPLACE VIEW im_agent_stale_read AS
SELECT r.operation_id
FROM im_agent_read r
WHERE r.grants IS NULL OR r.peers IS NULL OR NOT EXISTS (
    SELECT FROM im_agent_grant g JOIN im_member m USING(room_id,owner)
    WHERE g.room_id=r.room_id AND g.owner=r.owner AND g.mode='ACTIVE' AND g.version=r.grant_version)
   OR EXISTS (SELECT FROM jsonb_each_text(r.grants) item
       WHERE NOT EXISTS (SELECT FROM im_agent_grant peer JOIN im_member USING(room_id,owner)
           WHERE peer.room_id=r.room_id AND peer.owner=item.key::uuid AND peer.mode='ACTIVE'
             AND im_effective_grant(r.owner,peer.owner,peer.version)=item.value::bigint))
   OR EXISTS (SELECT FROM jsonb_each_text(r.peers) item
       WHERE im_pair_revision(r.owner,item.key::uuid)<>item.value::bigint)
   OR (r.audience_revision IS NOT NULL AND im_audience_revision(r.room_id,r.owner)<>r.audience_revision)
   OR EXISTS (SELECT FROM im_agent_source_pairs p WHERE p.operation_id=r.operation_id AND im_pair_blocked(p.owner,p.peer))
   OR EXISTS (SELECT FROM unnest(r.messages) message(id)
       WHERE NOT EXISTS (SELECT FROM im_message m WHERE m.id=message.id AND m.room_id=r.room_id
                         AND m.recalled_at IS NULL AND r.peers ? m.owner::text))
   OR EXISTS (SELECT FROM jsonb_each_text(r.tasks) t
       WHERE NOT EXISTS (SELECT FROM im_delegation d
           JOIN im_task_access a ON a.task_id=d.id AND a.owner=d.initiator
           JOIN im_task_access b ON b.task_id=d.id AND b.owner=d.peer
           WHERE d.id=t.key::uuid AND d.room_id=r.room_id AND r.owner IN (d.initiator,d.peer)
           AND r.grants ? (CASE WHEN r.owner=d.initiator THEN d.peer ELSE d.initiator END)::text
           AND d.version=t.value::bigint
           AND (d.state NOT IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
               OR least(d.expires_at,d.start_at)>clock_timestamp())));

-- A block must also end subscriptions to completed tasks and already queued
-- inputs. These have no pending task for the V175 cancellation trigger to close.
CREATE INDEX im_work_pair_stop ON im_work_subscription(owner,task_id) WHERE stopped_at IS NULL;
CREATE FUNCTION im_agent_stop_pair_work() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE im_work_subscription s SET stopped_at=clock_timestamp()
    FROM im_delegation d WHERE s.task_id=d.id AND s.stopped_at IS NULL
      AND s.owner IN (NEW.owner,NEW.peer)
      AND ((d.initiator=NEW.owner AND d.peer=NEW.peer) OR (d.peer=NEW.owner AND d.initiator=NEW.peer));
    RETURN NEW;
END $$;
CREATE TRIGGER im_work_block AFTER INSERT OR UPDATE OF blocked ON im_contact
    FOR EACH ROW WHEN (NEW.blocked) EXECUTE FUNCTION im_agent_stop_pair_work();

CREATE OR REPLACE VIEW im_work_current AS
SELECT s.*, d.version AS task_version, d.room_id, d.state, d.action, d.episode
FROM im_work_subscription s
JOIN im_delegation d ON d.id=s.task_id AND s.owner IN (d.initiator,d.peer)
JOIN im_task_access a ON a.task_id=d.id AND a.owner=d.initiator
JOIN im_task_access b ON b.task_id=d.id AND b.owner=d.peer
JOIN im_agent_grant g ON g.owner=s.owner AND g.room_id=d.room_id
    AND g.mode='ACTIVE' AND g.version=s.grant_version
JOIN im_agent_grant p ON p.owner=CASE WHEN d.initiator=s.owner THEN d.peer ELSE d.initiator END
    AND p.room_id=d.room_id AND p.mode='ACTIVE'
    AND im_effective_grant(s.owner,p.owner,p.version)=s.peer_grant_version
JOIN work_authorized w ON w.id=s.work_id AND w.owner_id=s.owner::text
WHERE s.stopped_at IS NULL AND NOT im_pair_blocked(s.owner,p.owner)
  AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL
  AND w.state IN ('WAITING','ACTIVE') AND d.action<>'REVOKED'
  AND (d.state NOT IN ('SUBMITTED','WORKING','INPUT_REQUIRED') OR least(d.expires_at,d.start_at)>clock_timestamp());
