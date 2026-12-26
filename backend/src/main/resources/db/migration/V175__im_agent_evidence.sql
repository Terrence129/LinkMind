-- An assistant rejoining a conversation cannot silently inherit previously completed delegations.
ALTER TABLE im_agent_grant ADD COLUMN granted_at timestamptz NOT NULL DEFAULT clock_timestamp();
-- Preserve a content commitment on new events. No copied user text and no guessed legacy hashes.
ALTER TABLE im_delegation_event ADD COLUMN artifact_digest text;
CREATE FUNCTION im_event_digest() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    SELECT encode(sha256(convert_to(jsonb_build_array(d.goal,d.scope,d.progress,d.result,
            extract(epoch FROM d.start_at),extract(epoch FROM d.end_at))::text,'UTF8')),'hex')
        INTO NEW.artifact_digest FROM im_delegation d WHERE d.id=NEW.task_id AND d.version=NEW.version;
    RETURN NEW;
END $$;
CREATE TRIGGER im_event_artifact BEFORE INSERT ON im_delegation_event FOR EACH ROW EXECUTE FUNCTION im_event_digest();

-- Direct and group collaboration have the same pair-wise block boundary.
CREATE FUNCTION im_agent_pair_blocked() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE im_delegation SET version=version+1,state='CANCELED',action='REVOKED',actor=NULL,
        progress='协作关系已结束',result=NULL,initiator_confirmed=false,peer_confirmed=false,
        updated_at=clock_timestamp()
    WHERE ((initiator=NEW.owner AND peer=NEW.peer) OR (peer=NEW.owner AND initiator=NEW.peer))
        AND state IN ('SUBMITTED','WORKING','INPUT_REQUIRED');
    DELETE FROM im_agent_draft WHERE command->>'kind'='DELEGATE' AND
        ((owner=NEW.owner AND command->'create'->>'peer'=NEW.peer::text)
        OR (owner=NEW.peer AND command->'create'->>'peer'=NEW.owner::text));
    RETURN NEW;
END $$;
CREATE TRIGGER im_agent_block AFTER INSERT OR UPDATE OF blocked ON im_contact
    FOR EACH ROW WHEN (NEW.blocked) EXECUTE FUNCTION im_agent_pair_blocked();

CREATE INDEX im_subscription_events ON im_work_subscription(event_id) WHERE event_id IS NOT NULL;
CREATE INDEX im_agent_draft_owner ON im_agent_draft(owner,expires_at);
CREATE INDEX im_agent_requested ON im_agent_grant(owner) WHERE mode='REQUESTED';
