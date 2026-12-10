-- Older foreground calls retain the request's message IDs and tool receipt IDs.
-- Restore the same origin graph that a new write would receive.
SELECT memory_record_conversation_origins(i.owner_id,r.item_id,r.revision,mc.message_ids,mc.tool_result_ids)
FROM conversation_tool_call op
JOIN conversation_model_call mc ON mc.turn_id=op.turn_id AND mc.sequence=op.step
JOIN memory_revision r ON r.item_id=(op.receipt->>'itemId')::uuid AND r.revision=(op.receipt->>'revision')::integer
JOIN memory_item i ON i.id=r.item_id
WHERE op.tool IN ('memory_save','memory_revise') AND op.state='SUCCEEDED'
  AND NOT EXISTS (SELECT FROM memory_evidence e WHERE e.item_id=r.item_id AND e.revision=r.revision
                    AND NOT e.confirmation AND strpos(e.quote,r.statement)>0);

-- Private background reviews before V32 did not persist their actual context IDs.
-- For a non-extractive legacy review, all revisions previously available to that
-- same owner's reviewer are possible sources. Retain the revision and its original
-- evidence, while allowing withdrawal of any possible input to suppress reuse.
WITH legacy AS MATERIALIZED (
    SELECT DISTINCT i.owner_id,r.item_id,r.revision,r.created_at FROM memory_revision r
    JOIN memory_item i ON i.id=r.item_id
    JOIN memory_evidence e USING(item_id,revision)
    JOIN conversation_message m ON m.id=e.source_id
    JOIN memory_dream_job j ON j.turn_id=m.turn_id AND j.owner_id=i.owner_id
    WHERE r.created_at < (SELECT installed_on FROM flyway_schema_history WHERE version='32' AND success)
      AND NOT EXISTS (SELECT FROM memory_evidence direct WHERE direct.item_id=r.item_id AND direct.revision=r.revision
                        AND NOT direct.confirmation AND strpos(direct.quote,r.statement)>0)
      AND NOT EXISTS (SELECT FROM conversation_tool_call op WHERE op.turn_id=m.turn_id AND op.tool IN ('memory_save','memory_revise')
                        AND op.receipt->>'itemId'=r.item_id::text AND op.receipt->>'revision'=r.revision::text)
)
INSERT INTO memory_social_context_dependency(item_id,revision,context_item,context_revision)
SELECT d.item_id,d.revision,old.item_id,old.revision FROM legacy d
JOIN memory_item i ON i.owner_id=d.owner_id JOIN memory_revision old ON old.item_id=i.id
WHERE old.created_at<d.created_at
ON CONFLICT DO NOTHING;
