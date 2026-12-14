-- Keep the old MAIN for execution receipts while allowing a fresh session.
DROP INDEX conversation_private_main;
CREATE UNIQUE INDEX conversation_private_main ON conversation(owner_id) WHERE entry='MAIN' AND deleted_at IS NULL;
ALTER TABLE assistant_preferences ADD COLUMN deleted boolean NOT NULL DEFAULT false;
ALTER TABLE memory_owner ADD COLUMN cleared_at timestamptz;

-- Preserve the existing eligibility checks. Old chat and late channel replay
-- cannot become memory sources again after a reset.
DO $$
DECLARE source_view text;
BEGIN
    FOREACH source_view IN ARRAY ARRAY['memory_user_source','memory_social_context'] LOOP
        EXECUTE format('CREATE OR REPLACE VIEW %I AS
            SELECT src.* FROM (%s) src
            WHERE NOT EXISTS (SELECT FROM memory_owner o WHERE o.owner_id=src.owner_id
                              AND src.occurred_at<=o.cleared_at)',
            source_view, rtrim(pg_get_viewdef(source_view::regclass,true), E'; \n'));
    END LOOP;
END $$;

CREATE FUNCTION memory_clear_shared(principal text) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO memory_owner(owner_id,version,cleared_at) VALUES(principal,1,clock_timestamp())
    ON CONFLICT(owner_id) DO UPDATE SET version=memory_owner.version+1,cleared_at=clock_timestamp();

    DELETE FROM memory_import_range r USING memory_job j WHERE j.owner_id=principal AND r.turn_id=j.turn_id;
    DELETE FROM memory_job WHERE owner_id=principal;
    DELETE FROM memory_topic_review WHERE owner_id=principal;
    DELETE FROM memory_operation WHERE owner_id=principal;
    DELETE FROM memory_topic_move WHERE owner_id=principal;
    DELETE FROM memory_topic_member WHERE owner_id=principal;
    DELETE FROM memory_entity_ref WHERE owner_id=principal;
    DELETE FROM memory_entity WHERE owner_id=principal;
    DELETE FROM memory_embedding WHERE owner_id=principal;
    DELETE FROM memory_citation_range WHERE owner_id=principal;
    DELETE FROM memory_source_exclusion WHERE owner_id=principal;
    DELETE FROM memory_draft_selection d USING memory_audience a WHERE a.owner_id=principal AND a.id=d.audience_id;
    DELETE FROM memory_grant WHERE owner_id=principal;
    DELETE FROM memory_audience WHERE owner_id=principal;
    DELETE FROM memory_identity_evidence WHERE owner_id=principal;
    DELETE FROM memory_social_group_reply r USING memory_social_feed f WHERE f.owner_id=principal AND f.id=r.feed_id;
    DELETE FROM memory_social_event e USING memory_social_feed f WHERE f.owner_id=principal AND f.id=e.feed_id;
    DELETE FROM memory_social_actor WHERE owner_id=principal;
    DELETE FROM memory_social_feed WHERE owner_id=principal;
    DELETE FROM memory_social_context_dependency d USING memory_item i WHERE i.owner_id=principal AND i.id=d.item_id;
    DELETE FROM memory_social_participant p USING memory_item i WHERE i.owner_id=principal AND i.id=p.item_id;
    DELETE FROM memory_context_passage p USING memory_item i WHERE i.owner_id=principal AND i.id=p.item_id;
    DELETE FROM memory_evidence e USING memory_item i WHERE i.owner_id=principal AND i.id=e.item_id;
    DELETE FROM memory_applicability a USING memory_item i WHERE i.owner_id=principal AND i.id=a.item_id;
    DELETE FROM memory_revision r USING memory_item i WHERE i.owner_id=principal AND i.id=r.item_id;
    DELETE FROM memory_item WHERE owner_id=principal;
END $$;
