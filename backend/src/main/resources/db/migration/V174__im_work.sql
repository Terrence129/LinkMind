-- One owner can choose one of their waiting Web assignments to receive a single status event.
-- The work_id never enters a room, the peer's account, or the shared event table.
CREATE TABLE im_work_subscription (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(), task_id uuid NOT NULL REFERENCES im_delegation,
    owner uuid NOT NULL REFERENCES user_account, after_version bigint NOT NULL,
    grant_version bigint NOT NULL, peer_grant_version bigint NOT NULL,
    work_id uuid NOT NULL REFERENCES delegated_work, work_version bigint NOT NULL,
    event_id uuid REFERENCES im_delegation_event, stopped_at timestamptz, created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE(work_id,event_id)
);
CREATE UNIQUE INDEX im_work_pending ON im_work_subscription(owner,task_id)
    WHERE event_id IS NULL AND stopped_at IS NULL;
CREATE INDEX im_work_event_input ON delegated_work_input(turn_id) WHERE source='a2a';

CREATE VIEW im_work_current AS
SELECT s.*, d.version AS task_version, d.room_id, d.state, d.action, d.episode
FROM im_work_subscription s
JOIN im_delegation d ON d.id=s.task_id AND s.owner IN (d.initiator,d.peer)
JOIN im_agent_grant g ON g.owner=s.owner AND g.room_id=d.room_id
    AND g.mode='ACTIVE' AND g.version=s.grant_version
JOIN im_agent_grant p ON p.owner=CASE WHEN d.initiator=s.owner THEN d.peer ELSE d.initiator END
    AND p.room_id=d.room_id AND p.mode='ACTIVE' AND p.version=s.peer_grant_version
JOIN work_authorized w ON w.id=s.work_id AND w.owner_id=s.owner::text
WHERE s.stopped_at IS NULL AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL
  AND w.state IN ('WAITING','ACTIVE') AND d.action<>'REVOKED'
  AND (d.state NOT IN ('SUBMITTED','WORKING','INPUT_REQUIRED') OR least(d.expires_at,d.start_at)>clock_timestamp());
