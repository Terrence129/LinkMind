-- psql -X -v owner=... -v since=... -v until=... -f scripts/audit-memory-quality.sql
-- Current visible revisions created in [since, until). Not a historical snapshot.
-- Run as an authorized local operator. Output contains only aggregate counts.
\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '30s';

WITH current_notes AS MATERIALIZED (
    SELECT r.owner_id,r.item_id,r.revision,r.created_at,t.episode_id,t.topic_id,t.entities_reviewed,
           s.assistant_speaker
    FROM memory_supported_revision r
    JOIN memory_applicability a USING (item_id,revision)
    JOIN memory_revision b USING (item_id,revision)
    LEFT JOIN memory_topic_member t USING (owner_id,item_id,revision)
    LEFT JOIN memory_social_context s ON s.owner_id=r.owner_id AND s.source_id=b.basis_source_id
    WHERE r.owner_id=:'owner' AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
      AND r.created_at>=:'since'::timestamptz AND r.created_at<:'until'::timestamptz
), citations AS (
    SELECT item_id,revision,e.source_id,e.source_version,e.quote
    FROM current_notes JOIN memory_evidence e USING (item_id,revision) WHERE NOT e.confirmation
    UNION
    SELECT item_id,revision,p.source_id,p.source_version,p.quote
    FROM current_notes JOIN memory_context_passage p USING (item_id,revision) WHERE p.cited
), attribution AS (
    SELECT c.item_id,c.revision,bool_and(s.assistant_speaker IS TRUE) AS assistant_only
    FROM citations c LEFT JOIN memory_social_context s
      ON s.owner_id=:'owner' AND s.source_id=c.source_id AND s.source_version=c.source_version
    WHERE memory_origin_passage_visible(:'owner',c.source_id,c.source_version,c.quote)
    GROUP BY c.item_id,c.revision
)
SELECT count(*) AS active_revisions,count(*) FILTER (WHERE entities_reviewed) AS reviewed,
       count(DISTINCT topic_id) AS topics,count(DISTINCT episode_id) AS episodes,
       count(*) FILTER (WHERE episode_id=item_id) AS default_episode_ids,
       count(*) FILTER (WHERE assistant_speaker) AS assistant_primary,
       count(*) FILTER (WHERE assistant_speaker AND assistant_only) AS only_assistant_citations
FROM current_notes LEFT JOIN attribution USING (item_id,revision);

-- Same originating event, without matching text or inferring shared permissions.
WITH both_paths AS (
    SELECT DISTINCT c.id,u.turn_id,e.id AS social_turn,u.original=s.body AS same_body
    FROM memory_user_source u
    JOIN channel_owner_origin o ON o.turn_id=u.turn_id AND o.initial
    JOIN channel_event c ON c.id=o.event_id AND c.owner_id=u.owner_id AND c.verified_owner
    JOIN channel_resource r ON (r.owner_id,r.connection_id,r.thread_id)=(c.owner_id,c.connection_id,c.thread_id)
    JOIN memory_social_feed f ON f.owner_id=c.owner_id AND f.matter_id=r.conversation_id AND f.channel_key=c.thread_id
    JOIN memory_social_event e ON e.feed_id=f.id AND e.external_message=c.message_id
    JOIN memory_social_context s ON s.owner_id=c.owner_id AND s.source_id=e.id AND s.owner_speaker
    WHERE u.owner_id=:'owner' AND u.occurred_at>=:'since'::timestamptz AND u.occurred_at<:'until'::timestamptz
)
SELECT count(DISTINCT p.id) AS shared_events,count(DISTINCT p.id) FILTER (WHERE same_body) AS same_text,
       count(DISTINCT p.id) FILTER (WHERE a.id IS NOT NULL AND b.id IS NOT NULL) AS two_jobs,
       count(DISTINCT p.id) FILTER (WHERE jsonb_array_length(a.usage)>0 AND jsonb_array_length(b.usage)>0) AS both_metered
FROM both_paths p
LEFT JOIN memory_job a ON a.owner_id=:'owner' AND a.kind='ANALYZE' AND a.turn_id=p.turn_id
LEFT JOIN memory_job b ON b.owner_id=:'owner' AND b.kind='ANALYZE' AND b.turn_id=p.social_turn;

-- A job can have multiple usage records or none. Missing cost stays NULL.
SELECT j.kind,count(*) AS jobs,count(*) FILTER (WHERE completed_at IS NULL) AS unfinished,
       count(*) FILTER (WHERE failed_at IS NOT NULL) AS failed,
       count(*) FILTER (WHERE stopped_at IS NOT NULL) AS stopped,
       count(*) FILTER (WHERE j.covered_by IS NOT NULL) AS covered_jobs,
       count(u.tokens) AS jobs_with_tokens,sum(u.calls) AS metered_calls,
       sum(u.input_tokens) AS recorded_input,sum(u.cached) AS recorded_cache_hits,
       sum(u.tokens) AS recorded_total_tokens
FROM memory_job j
CROSS JOIN LATERAL (
    SELECT count(*) AS calls,sum((v->>'total_tokens')::bigint) AS tokens,
        sum(coalesce(v->>'input_tokens',v->>'prompt_tokens')::bigint) AS input_tokens,
        sum(coalesce(v->>'prompt_cache_hit_tokens',v#>>'{input_tokens_details,cached_tokens}',
            v#>>'{prompt_tokens_details,cached_tokens}')::bigint) AS cached
    FROM jsonb_array_elements(j.usage) v
) u
WHERE j.owner_id=:'owner' AND j.queued_at>=:'since'::timestamptz AND j.queued_at<:'until'::timestamptz
GROUP BY j.kind ORDER BY j.kind;
-- V120. Identity coverage and current embeddings are snapshots, independent of the job window.
SELECT to_regprocedure('memory_linked_profiles(text)') IS NOT NULL AS has_profiles \gset
\if :has_profiles
SELECT profile->>'basis' AS basis,count(*) AS profiles,
       sum(jsonb_array_length(profile->'accounts')) AS accounts,
       count(*) FILTER (WHERE jsonb_array_length(profile->'accounts')<2) AS single_visible_account
FROM memory_linked_profiles(:'owner') GROUP BY 1 ORDER BY 1;

WITH current_window AS MATERIALIZED (
    SELECT DISTINCT a.item_id,a.revision
    FROM memory_item i JOIN memory_applicability a ON a.item_id=i.id
    WHERE i.owner_id=:'owner' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
), supported AS MATERIALIZED (
    SELECT DISTINCT item_id,revision FROM memory_supported_revision
    WHERE owner_id=:'owner' AND state='PUBLISHED'
)
SELECT count(*) FILTER (WHERE s.item_id IS NOT NULL) AS supported_now,
       count(*) FILTER (WHERE s.item_id IS NOT NULL AND e.item_id IS NULL) AS missing_embeddings,
       count(*) FILTER (WHERE s.item_id IS NULL AND e.item_id IS NOT NULL) AS unsupported_embeddings
FROM current_window w LEFT JOIN supported s USING(item_id,revision)
LEFT JOIN memory_embedding e ON e.owner_id=:'owner' AND e.item_id=w.item_id AND e.revision=w.revision;
\endif
-- V124. Inspect current direct group references, never merge by the display name.
SELECT to_regclass('memory_group_source') IS NOT NULL AS has_group_source \gset
\if :has_group_source
WITH rooms AS (
    SELECT g.conversation_id,count(DISTINCT x.entity_id) AS profiles,
           bool_or(x.entity_id<>g.entity_id) AS needs_review
    FROM memory_group_source g JOIN memory_entity_ref x USING(owner_id,item_id,revision)
    JOIN memory_supported_revision r USING(owner_id,item_id,revision)
    JOIN memory_applicability a USING(item_id,revision)
    WHERE g.owner_id=:'owner' AND r.state='PUBLISHED'
      AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
      AND (g.entity_id=x.entity_id OR (g.kind=ANY(x.kinds) AND
        translate(lower(x.label),E' \t\r\n　','') IN
        (translate(lower(g.label),E' \t\r\n　',''),translate(lower(g.title),E' \t\r\n　',''))))
    GROUP BY g.conversation_id
)
SELECT count(*) AS source_groups,count(*) FILTER (WHERE profiles>1) AS split_group_candidates,
       count(*) FILTER (WHERE needs_review) AS possible_mismatches FROM rooms;
\endif
ROLLBACK;
