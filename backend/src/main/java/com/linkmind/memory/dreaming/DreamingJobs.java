package com.linkmind.memory.dreaming;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class DreamingJobs {
    private final NamedParameterJdbcTemplate jdbc;
    private final boolean enabled;
    private final ObjectMapper json;

    public DreamingJobs(NamedParameterJdbcTemplate jdbc, ObjectMapper json,
                        @Value("${linkmind.memory.dreaming-enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
        this.json = json;
    }

    // Called inside the transaction that marks the turn COMPLETED.
    public void enqueue(UUID turn) {
        if (!enabled) return;
        jdbc.update("""
                INSERT INTO memory_job(turn_id, owner_id)
                SELECT t.id, c.owner_id FROM conversation_turn t
                JOIN conversation_available c ON c.id=t.conversation_id
                WHERE t.id=:turn AND t.state='COMPLETED' AND c.entry IN ('MAIN','CHAT')
                  AND EXISTS (SELECT 1 FROM memory_fragment f WHERE f.turn_id=t.id AND f.owner_id=c.owner_id)
                ON CONFLICT DO NOTHING
                """, Map.of("turn", turn));
    }

    public void enqueueOrganization(String owner, UUID turn, UUID item, int revision) {
        if (!enabled) return;
        jdbc.update("""
                INSERT INTO memory_job(kind,owner_id,turn_id,item_id,item_revision)
                VALUES('ORGANIZE',:owner,:turn,:item,:revision) ON CONFLICT DO NOTHING
                """,Map.of("owner",owner,"turn",turn,"item",item,"revision",revision));
    }

    Set<String> organizerOwners(Set<String> owners) {
        return enabled ? owners : Set.of();
    }

    record Range(int start, int end, String version, int failures) {}

    // The Cookbook counts a source as covered from the actual completed analyzer.
    // LinkMind records the original source bounds and settles coverage with publication.
    boolean hasRanges(Job job) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT FROM memory_import_range WHERE turn_id=:turn)",keys(job),Boolean.class));
    }

    void insertRange(Job job,Range range,String state) {
        jdbc.update("""
                INSERT INTO memory_import_range(turn_id,start_offset,end_offset,source_version,state)
                VALUES(:turn,:start,:end,:version,:state) ON CONFLICT DO NOTHING
                """,Map.of("turn",job.turn(),"start",range.start(),"end",range.end(),"version",range.version(),"state",state));
    }

    Optional<Range> nextRange(Job job) {
        return jdbc.query("""
                SELECT start_offset,end_offset,source_version,failures FROM memory_import_range
                WHERE turn_id=:turn AND state='PENDING' ORDER BY start_offset LIMIT 1
                """,keys(job),(row,index)->new Range(row.getInt(1),row.getInt(2),row.getString(3),row.getInt(4)))
                .stream().findFirst();
    }

    /** Reuse the source turn as the queue identity, including after cancellation or replay. */
    public JsonNode startImport(String owner, UUID turn, UUID source, UUID operation) {
        if (!enabled) return json.createObjectNode().put("status","MEMORY_PROCESSING_DISABLED");
        jdbc.update("""
                INSERT INTO memory_job(turn_id,owner_id,import_id,import_source)
                SELECT :turn,:owner,:operation,:source WHERE EXISTS (
                    SELECT FROM memory_reference_source s
                    WHERE s.turn_id=:turn AND s.owner_id=:owner AND s.source_id=:source)
                ON CONFLICT DO NOTHING
                """, Map.of("owner",owner,"turn",turn,"source",source,"operation",operation));
        var rows=jdbc.queryForList("""
                SELECT import_id FROM memory_job WHERE kind='ANALYZE' AND turn_id=:turn AND owner_id=:owner AND import_source=:source
                """,Map.of("owner",owner,"turn",turn,"source",source),UUID.class);
        return rows.isEmpty() ? json.createObjectNode().put("status","NOT_AVAILABLE") : receipt(owner,rows.getFirst());
    }

    public JsonNode receipt(String owner, UUID id) {
        var rows=jdbc.queryForList("""
                SELECT CASE WHEN j.stopped_at IS NOT NULL THEN 'STOPPED'
                            WHEN j.failed_at IS NOT NULL THEN 'FAILED'
                            WHEN j.completed_at IS NOT NULL THEN 'COMPLETED' ELSE 'PROCESSING' END AS status,
                    j.import_id,j.import_source,j.reviewed_pages,j.last_failure,j.retry_count,j.last_retry_reason,
                    j.claim_id IS NOT NULL AS claimed,j.prepared_analysis IS NOT NULL AS prepared,
                    EXISTS (SELECT FROM memory_reference_source s WHERE s.owner_id=j.owner_id
                        AND s.turn_id=j.turn_id AND s.source_id=j.import_source) AS source_available,
                    coverage.done,coverage.todo,coverage.failed,coverage.planned,
                    CASE WHEN p.item_id<>target.item_id AND p.outcome IN ('PUBLISHED','MERGED')
                         THEN 'MERGED' ELSE p.outcome END AS outcome,
                    p.reason,p.source_id,coalesce(target.item_id,p.item_id) AS item_id,
                    coalesce(target.revision,p.revision) AS revision,r.statement,r.state AS revision_state,
                    CASE WHEN r.state='PUBLISHED' THEN EXISTS (
                        SELECT FROM memory_applicability a WHERE a.item_id=r.item_id AND a.revision=r.revision)
                    ELSE false END AS readable
                FROM memory_job j JOIN conversation_turn t ON t.id=j.turn_id
                JOIN conversation_available c ON c.id=t.conversation_id AND c.owner_id=j.owner_id
                CROSS JOIN LATERAL (
                    SELECT count(*) FILTER (WHERE state='DONE') AS done,
                        count(*) FILTER (WHERE state='PENDING') AS todo,
                        count(*) FILTER (WHERE state='FAILED') AS failed,
                        count(*) AS planned
                    FROM memory_import_range WHERE turn_id=j.turn_id AND state<>'SPLIT'
                ) coverage
                LEFT JOIN memory_operation p ON p.owner_id=j.owner_id AND p.analysis_turn_id=j.turn_id
                LEFT JOIN LATERAL memory_merge_target(j.owner_id,p.item_id,p.revision) target ON p.item_id IS NOT NULL
                LEFT JOIN memory_supported_revision r ON r.owner_id=j.owner_id AND r.item_id=target.item_id AND r.revision=target.revision
                WHERE j.owner_id=:owner AND j.import_id=:id
                ORDER BY CASE p.outcome WHEN 'PUBLISHED' THEN 0 WHEN 'MERGED' THEN 1 ELSE 2 END,p.operation_id
                """,Map.of("owner",owner,"id",id));
        if (rows.isEmpty()) return json.createObjectNode().put("status","NOT_AVAILABLE");
        var job=rows.getFirst();
        var result=json.createObjectNode().put("status",job.get("status").toString())
                .put("importId",id.toString()).put("sourceId",job.get("import_source").toString())
                .put("reviewedPages",(Integer)job.get("reviewed_pages")).put("retries",(Integer)job.get("retry_count"));
        result.put("resumable","FAILED".equals(job.get("status")) && Boolean.TRUE.equals(job.get("source_available")));
        result.put("reviewedRanges",(Long)job.get("done")).put("remainingRanges",(Long)job.get("todo"))
                .put("failedRanges",(Long)job.get("failed")).put("totalRanges",(Long)job.get("planned"));
        if ("PROCESSING".equals(job.get("status"))) result.put("stage",Boolean.TRUE.equals(job.get("claimed"))
                ? Boolean.TRUE.equals(job.get("prepared")) ? "SAVING" : "EXTRACTING"
                : job.get("last_failure")!=null ? "RETRYING" : "QUEUED");
        if (job.get("last_failure")!=null) result.put("reason",job.get("last_failure").toString());
        if (job.get("last_retry_reason")!=null) result.put("lastRetryReason",job.get("last_retry_reason").toString());
        var entries=result.putArray("entries");
        var seen=new java.util.HashSet<String>();
        int published=0, updated=0, merged=0, unsaved=0, unavailable=0;
        for (var row:rows) {
            if (row.get("outcome")==null) continue;
            String outcome=row.get("outcome").toString();
            Object item=row.get("item_id"), revision=row.get("revision");
            if (item!=null && !seen.add(item+"/"+revision)) continue;
            boolean readable=Boolean.TRUE.equals(row.get("readable"));
            if (item!=null && !readable) outcome="UNAVAILABLE";
            if (readable && "PENDING".equals(outcome)) outcome="PUBLISHED";
            switch (outcome) {
                case "PUBLISHED" -> published++;
                case "MERGED" -> merged++;
                case "UPDATED" -> updated++;
                case "UNAVAILABLE" -> unavailable++;
                default -> unsaved++;
            }
            var entry=entries.addObject().put("outcome",outcome);
            if (row.get("reason")!=null && !"PUBLISHED".equals(outcome)) entry.put("reason",row.get("reason").toString());
            if (row.get("source_id")!=null) entry.put("sourceId",row.get("source_id").toString());
            if (readable) entry.put("itemId",item.toString()).put("revision",(Integer)revision)
                    .put("statement",row.get("statement").toString());
        }
        return result.put("published",published).put("updated",updated).put("merged",merged)
                .put("unsaved",unsaved).put("unavailable",unavailable);
    }

    public JsonNode recent(String owner, boolean activeOnly) {
        var ids=jdbc.queryForList("""
                SELECT j.import_id FROM memory_job j JOIN conversation_turn t ON t.id=j.turn_id
                JOIN conversation_available c ON c.id=t.conversation_id AND c.owner_id=j.owner_id
                WHERE j.owner_id=:owner AND j.import_id IS NOT NULL AND (NOT :activeOnly OR j.completed_at IS NULL)
                ORDER BY j.queued_at DESC LIMIT 5
                """,Map.of("owner",owner,"activeOnly",activeOnly),UUID.class);
        if (activeOnly && ids.size()==1) return stopImport(owner,ids.getFirst());
        var out=json.createObjectNode().put("status",ids.isEmpty() ? "NOT_AVAILABLE"
                : activeOnly ? "SELECTION_REQUIRED" : "SUCCEEDED");
        var imports=out.putArray("imports");
        for (UUID id:ids) {
            if (activeOnly) imports.add(id.toString());
            else imports.add(receipt(owner,id));
        }
        return out;
    }

    public JsonNode stopImport(String owner, UUID id) {
        jdbc.update("""
                UPDATE memory_job j SET stopped_at=now(),completed_at=now(),claim_id=NULL,last_failure=NULL,prepared_analysis=NULL
                FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
                WHERE j.turn_id=t.id AND c.owner_id=:owner AND j.owner_id=:owner AND j.import_id=:id AND j.completed_at IS NULL
                """,Map.of("owner",owner,"id",id));
        return receipt(owner,id);
    }

    public JsonNode resumeImport(String owner, UUID id) {
        if (!enabled) return json.createObjectNode().put("status","MEMORY_PROCESSING_DISABLED");
        jdbc.update("""
                WITH renewed AS (
                    UPDATE memory_job j SET completed_at=NULL,failed_at=NULL,claim_id=NULL,available_at=now(),
                        page_failures=0,last_failure=NULL
                    FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
                    WHERE j.turn_id=t.id AND c.owner_id=:owner AND j.owner_id=:owner AND j.import_id=:id
                        AND j.failed_at IS NOT NULL AND j.stopped_at IS NULL
                        AND EXISTS (SELECT FROM memory_reference_source s WHERE s.owner_id=j.owner_id
                            AND s.turn_id=j.turn_id AND s.source_id=j.import_source)
                    RETURNING j.turn_id
                )
                UPDATE memory_import_range r SET state='PENDING',failures=0,reason=NULL
                FROM renewed WHERE r.turn_id=renewed.turn_id AND r.state='FAILED'
                """,Map.of("owner",owner,"id",id));
        return receipt(owner,id);
    }

    public void stopTurnImport(String owner, UUID turn) {
        jdbc.update("""
                UPDATE memory_job SET stopped_at=now(),completed_at=now(),claim_id=NULL,last_failure=NULL,prepared_analysis=NULL
                WHERE kind='ANALYZE' AND owner_id=:owner AND turn_id=:turn AND import_id IS NOT NULL AND completed_at IS NULL
                """,Map.of("owner",owner,"turn",turn));
    }

    boolean claimed(Job job) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM memory_job
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim AND completed_at IS NULL)
                """, keys(job), Boolean.class));
    }

    void result(Job job, UUID operation, String source, String outcome, String reason, JsonNode receipt) {
        var params=new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                .addValue("owner",job.owner()).addValue("turn",job.turn()).addValue("operation",operation).addValue("source",source)
                .addValue("outcome",outcome).addValue("reason",reason)
                .addValue("item",receipt.path("itemId").asString(null)).addValue("revision",receipt.path("revision").asInt(0));
        jdbc.update("""
                INSERT INTO memory_operation(owner_id,operation_id,analysis_turn_id,source_id,outcome,reason,item_id,revision)
                VALUES(:owner,:operation,:turn,CAST(:source AS uuid),:outcome,:reason,CAST(:item AS uuid),nullif(:revision,0))
                ON CONFLICT (owner_id,operation_id) DO UPDATE SET analysis_turn_id=excluded.analysis_turn_id,
                    source_id=excluded.source_id,outcome=excluded.outcome,reason=excluded.reason,
                    item_id=excluded.item_id,revision=excluded.revision
                WHERE memory_operation.outcome IS NULL
                """,params);
    }

    public Optional<Job> claim(Set<String> owners) {
        if (!enabled || owners.isEmpty()) return Optional.empty();
        var params = Map.of("owners", owners, "claim", UUID.randomUUID());
        return jdbc.query("""
                WITH next AS (
                    SELECT turn_id, available_at AS ready_at FROM memory_job
                    WHERE kind='ANALYZE' AND owner_id IN (:owners) AND completed_at IS NULL AND available_at <= now()
                    ORDER BY available_at, turn_id FOR UPDATE SKIP LOCKED LIMIT 1
                )
                UPDATE memory_job j SET claim_id=:claim, attempt=attempt+1,
                    available_at=now()+interval '2 minutes'
                FROM next LEFT JOIN memory_social_event e ON e.id=next.turn_id
                LEFT JOIN memory_social_feed f ON f.id=e.feed_id
                JOIN conversation_turn t ON t.id=coalesce(f.model_turn,next.turn_id)
                WHERE j.kind='ANALYZE' AND j.turn_id=next.turn_id
                RETURNING j.turn_id,j.claim_id,j.owner_id,t.conversation_id,t.provider,t.model,t.configuration::text,e.id IS NOT NULL,
                    j.review_key,j.next_source,j.next_offset,j.last_failure,j.import_source,
                    extract(epoch from (statement_timestamp()-next.ready_at))*1000
                """, params, (r, i) -> new Job(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                r.getString(3), r.getObject(4, UUID.class), r.getString(5), r.getString(6), r.getString(7), r.getBoolean(8),
                r.getObject(9, UUID.class),r.getInt(10),r.getInt(11),r.getString(12),r.getObject(13,UUID.class),r.getLong(14)))
                .stream().findFirst();
    }

    // Include intervening corrections even when their wording has no lexical overlap with this older input.
    List<Map<String, Object>> laterRevisions(Job job) {
        return jdbc.queryForList("""
                WITH changed AS MATERIALIZED (
                    SELECT r.* FROM memory_revision r JOIN memory_item i ON i.id=r.item_id
                    WHERE i.owner_id=:owner AND NOT i.forgotten AND i.current_revision=r.revision
                      AND r.state='PUBLISHED' AND r.created_at >= (SELECT created_at FROM conversation_turn WHERE id=:turn)
                )
                SELECT r.item_id::text AS "itemId", r.revision, r.revision AS "expectedRevision",
                       r.statement, r.valid_from::text AS "validFrom", r.valid_until::text AS "validUntil"
                FROM changed r JOIN LATERAL (
                    SELECT 1 FROM memory_supported_revision supported
                    WHERE supported.item_id=r.item_id AND supported.revision=r.revision LIMIT 1
                ) live ON true ORDER BY r.created_at DESC,r.item_id LIMIT 65
                """, Map.of("owner", job.owner(), "turn", job.turn()));
    }

    Map<String,Object> speaker(Job job) {
        var rows = jdbc.queryForList("""
                SELECT actor_id::text AS "actorId", source_name AS "speaker",application, matter_label AS "matter",
                       (SELECT mapping_version FROM memory_social_actor a WHERE a.id=s.actor_id) AS "mappingVersion",
                       person_name AS "confirmedName", source_version AS "sourceVersion", matter_id::text AS "matterId",
                       (SELECT string_agg(DISTINCT concat(a.id,'/',a.mapping_version),',' ORDER BY concat(a.id,'/',a.mapping_version))
                        FROM memory_revision b JOIN memory_social_participant p USING(item_id,revision)
                        JOIN memory_social_actor a ON a.id=p.actor_id
                        WHERE b.basis_source_id=:event AND p.mapping_version<>a.mapping_version) AS "changedParticipants",
                       (SELECT md5(string_agg(DISTINCT concat(d.context_item,'/',d.context_revision),',' ORDER BY concat(d.context_item,'/',d.context_revision)))
                        FROM memory_revision b JOIN memory_social_context_dependency d USING(item_id,revision)
                        WHERE b.basis_source_id=:event AND NOT EXISTS (SELECT FROM memory_supported_revision r
                            WHERE r.item_id=d.context_item AND r.revision=d.context_revision)) AS "withdrawnContext"
                FROM memory_social_context s WHERE owner_id=:owner AND source_id=:event
                """,Map.of("owner",job.owner(),"event",job.turn()));
        return rows.isEmpty() ? Map.of() : rows.getFirst();
    }

    List<Map<String,Object>> collaborationRevisions(Job job) {
        return jdbc.queryForList("""
                SELECT r.item_id::text AS "itemId",r.revision,r.current_revision AS "expectedRevision",r.statement,
                       r.valid_from::text AS "validFrom",r.valid_until::text AS "validUntil",
                       memory_social_roles(r.item_id,r.revision)::text AS roles,
                       memory_social_actor_can_update(s.source_id,r.item_id,r.revision) AS "actorCanUpdate"
                FROM memory_social_context s JOIN memory_item i ON i.owner_id=s.owner_id AND i.matter_id=s.matter_id
                JOIN memory_supported_revision r ON r.item_id=i.id AND r.revision=r.current_revision
                WHERE s.owner_id=:owner AND s.source_id=:event AND r.state='PUBLISHED'
                ORDER BY r.created_at DESC,r.item_id LIMIT 65
                """,Map.of("owner",job.owner(),"event",job.turn()));
    }

    Optional<JsonNode> prepared(Job job, UUID page, long version) {
        return jdbc.query("""
                SELECT prepared_analysis::text FROM memory_job
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim AND completed_at IS NULL
                    AND prepared_page=:page AND prepared_version=:version AND prepared_analysis IS NOT NULL
                """,Map.of("turn",job.turn(),"claim",job.claim(),"page",page,"version",version),
                (row,index)->json.readTree(row.getString(1))).stream().findFirst();
    }

    boolean prepare(Job job, UUID page, long version, JsonNode analysis) {
        return jdbc.update("""
                UPDATE memory_job SET prepared_page=:page,prepared_version=:version,prepared_analysis=CAST(:analysis AS jsonb)
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim AND completed_at IS NULL
                """,Map.of("turn",job.turn(),"claim",job.claim(),"page",page,"version",version,"analysis",analysis.toString()))==1;
    }


    boolean lockClaim(Job job) {
        return !jdbc.queryForList("""
                SELECT 1 FROM memory_job WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim
                 AND completed_at IS NULL FOR UPDATE
                """, keys(job), Integer.class).isEmpty();
    }

    void advance(Job job, UUID key, int source, int offset, boolean finished, boolean limited, int proposals, String usage) {
        jdbc.update("""
                UPDATE memory_job SET claim_id=NULL, last_failure=NULL, page_failures=0, available_at=now(),prepared_analysis=NULL,
                    completed_at=CASE WHEN :finished THEN now() END,
                    reviewed_pages=CASE WHEN review_key=:key THEN reviewed_pages+1 ELSE 1 END,
                    limited_context_pages=CASE WHEN review_key=:key THEN limited_context_pages ELSE 0 END
                        + CASE WHEN :limited THEN 1 ELSE 0 END,
                    proposal_count=CASE WHEN review_key=:key THEN coalesce(proposal_count,0) ELSE 0 END + :proposals,
                    usage=CAST(:usage AS jsonb),source_count=:source,next_source=:source,next_offset=:offset,review_key=:key
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim
                """,Map.of("turn",job.turn(),"claim",job.claim(),"key",key,"source",source,"offset",offset,
                            "finished",finished,"limited",limited,"proposals",proposals,"usage",usage));
    }

    void retry(Job job, String reason) {
        jdbc.update("""
                UPDATE memory_job SET claim_id=NULL,last_failure=:reason,last_retry_reason=:reason,retry_count=retry_count+1,
                  page_failures=page_failures+CASE WHEN :reason='SNAPSHOT_CHANGED' THEN 0 ELSE 1 END,
                  prepared_analysis=CASE WHEN :reason='SNAPSHOT_CHANGED' OR page_failures>=2 THEN NULL ELSE prepared_analysis END,
                  failed_at=CASE WHEN (:reason<>'SNAPSHOT_CHANGED' AND page_failures>=2)
                    OR :reason='MINIMUM_REVIEW_EXCEEDS_CAPACITY' THEN now() END,
                  completed_at=CASE WHEN (:reason<>'SNAPSHOT_CHANGED' AND page_failures>=2)
                    OR :reason='MINIMUM_REVIEW_EXCEEDS_CAPACITY' THEN now() END,
                  available_at=now()+make_interval(secs=>CASE WHEN :reason='SNAPSHOT_CHANGED'
                    THEN 1 ELSE 2*(1<<LEAST(page_failures,3)) END)
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim AND completed_at IS NULL
                """, Map.of("turn", job.turn(), "claim", job.claim(), "reason", reason));
    }

    void finishImport(Job job, Range range, String usage) {
        if (range!=null) updateRange(job,range,"DONE",null);
        settleImport(job,range==null ? 0 : 1,usage,null);
    }

    void splitImport(Job job, Range range, int middle, String reason) {
        updateRange(job,range,"SPLIT",reason);
        insertRange(job,new Range(range.start(),middle,range.version(),0),"PENDING");
        insertRange(job,new Range(middle,range.end(),range.version(),0),"PENDING");
        settleImport(job,0,null,reason);
    }

    void pauseImport(Job job,String reason) {
        jdbc.update("""
                UPDATE memory_job SET claim_id=NULL,completed_at=now(),failed_at=now(),
                    last_failure=:reason,last_retry_reason=:reason,retry_count=retry_count+1
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim
                """,Map.of("turn",job.turn(),"claim",job.claim(),"reason",reason));
    }

    void retryImport(Job job, Range range, String reason, boolean permanent) {
        boolean exhausted=permanent || !"SNAPSHOT_CHANGED".equals(reason) && range.failures()>=2;
        updateRange(job,range,exhausted ? "FAILED" : "PENDING",reason);
        if (exhausted) {
            settleImport(job,0,null,reason);
            return;
        }
        jdbc.update("""
                UPDATE memory_job SET claim_id=NULL,last_failure=:reason,last_retry_reason=:reason,
                    retry_count=retry_count+1, available_at=now()+make_interval(secs=>:delay)
                WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim
                """,Map.of("turn",job.turn(),"claim",job.claim(),"reason",reason,"delay",
                "SNAPSHOT_CHANGED".equals(reason) ? 1 : 2*(1<<range.failures())));
    }

    private void settleImport(Job job,int covered,String usage,String failure) {
        var params=new org.springframework.jdbc.core.namedparam.MapSqlParameterSource(keys(job))
                .addValue("covered",covered).addValue("usage",usage).addValue("failure",failure);
        jdbc.update("""
                WITH coverage AS (
                    SELECT count(*) FILTER (WHERE state='PENDING') AS remaining,
                        min(reason) FILTER (WHERE state='FAILED') AS incomplete
                    FROM memory_import_range WHERE turn_id=:turn
                )
                UPDATE memory_job SET claim_id=NULL,available_at=now(),prepared_analysis=NULL,
                    reviewed_pages=reviewed_pages+:covered,usage=coalesce(CAST(:usage AS jsonb),usage),
                    completed_at=CASE WHEN coverage.remaining=0 THEN now() END,
                    failed_at=CASE WHEN coverage.remaining=0 AND coverage.incomplete IS NOT NULL THEN now() END,
                    last_failure=coalesce(CAST(:failure AS text),coverage.incomplete),
                    last_retry_reason=coalesce(CAST(:failure AS text),last_retry_reason),
                    retry_count=retry_count+CASE WHEN CAST(:failure AS text) IS NULL THEN 0 ELSE 1 END
                FROM coverage WHERE kind='ANALYZE' AND turn_id=:turn AND claim_id=:claim
                """,params);
    }

    private void updateRange(Job job,Range range,String state,String reason) {
        var params=new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                .addValue("turn",job.turn()).addValue("lo",range.start()).addValue("hi",range.end())
                .addValue("state",state).addValue("reason",reason);
        jdbc.update("""
                UPDATE memory_import_range SET state=:state,reason=:reason,
                    failures=failures+CASE WHEN CAST(:reason AS text) IS NULL OR :reason='SNAPSHOT_CHANGED' THEN 0 ELSE 1 END
                WHERE turn_id=:turn AND start_offset=:lo AND end_offset=:hi AND state='PENDING'
                """,params);
    }

    private Map<String, UUID> keys(Job job) { return Map.of("turn", job.turn(), "claim", job.claim()); }

    public record Job(UUID turn, UUID claim, String owner, UUID conversation, String provider, String model,
                      String configuration, boolean observed, UUID reviewKey, int nextSource, int nextOffset,String lastFailure,UUID importSource,long queueMillis) {
        boolean importing() { return importSource != null; }
    }
}
