package com.linkmind.memory.dreaming;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class DreamingJobs {
    private final DreamingJobsMapper mapper;
    private final boolean enabled;
    private final ObjectMapper json;

    public DreamingJobs(DreamingJobsMapper mapper, ObjectMapper json,
                        @Value("${linkmind.memory.dreaming-enabled}") boolean enabled) {
        this.mapper = mapper;
        this.enabled = enabled;
        this.json = json;
    }

    // Called inside the transaction that marks the turn COMPLETED.
    public void enqueue(UUID turn) {
        if (!enabled) return;
        mapper.enqueue(turn);
    }

    public void enqueueOrganization(String owner, UUID turn, UUID item, int revision) {
        if (!enabled) return;
        mapper.enqueueOrganization(owner, turn, item, revision);
    }

    Set<String> organizerOwners(Set<String> owners) {
        return enabled ? owners : Set.of();
    }

    record Range(int start, int end, String version, int failures) {}

    // The Cookbook counts a source as covered from the actual completed analyzer.
    // LinkMind records the original source bounds and settles coverage with publication.
    boolean hasRanges(Job job) {
        return mapper.hasRanges(job.turn());
    }

    void insertRange(Job job,Range range,String state) {
        mapper.insertRange(job.turn(), range.start(), range.end(), range.version(), state);
    }

    Optional<Range> nextRange(Job job) {
        return mapper.nextRange(job.turn());
    }

    /** Reuse the source turn as the queue identity, including after cancellation or replay. */
    public JsonNode startImport(String owner, UUID turn, UUID source, UUID operation) {
        if (!enabled) return json.createObjectNode().put("status","MEMORY_PROCESSING_DISABLED");
        mapper.startImport(owner, turn, source, operation);
        var rows=mapper.importIds(owner, turn, source);
        return rows.isEmpty() ? json.createObjectNode().put("status","NOT_AVAILABLE") : receipt(owner,rows.getFirst());
    }

    public JsonNode receipt(String owner, UUID id) {
        var rows=mapper.receipt(owner, id);
        if (rows.isEmpty()) return json.createObjectNode().put("status","NOT_AVAILABLE");
        var job = rows.getFirst();
        var result = json.createObjectNode().put("status", job.status())
                .put("importId", id.toString()).put("sourceId", job.source().toString())
                .put("reviewedPages", job.reviewedPages()).put("retries", job.retries());
        result.put("resumable", "FAILED".equals(job.status()) && job.sourceAvailable());
        result.put("reviewedRanges", job.done()).put("remainingRanges", job.todo())
                .put("failedRanges", job.failed()).put("totalRanges", job.planned());
        if ("PROCESSING".equals(job.status())) result.put("stage", job.claimed()
                ? job.prepared() ? "SAVING" : "EXTRACTING"
                : job.lastFailure()!=null ? "RETRYING" : "QUEUED");
        if (job.lastFailure()!=null) result.put("reason", job.lastFailure());
        if (job.lastRetryReason()!=null) result.put("lastRetryReason", job.lastRetryReason());
        var entries = result.putArray("entries");
        var seen = new HashSet<String>();
        int published=0, updated=0, merged=0, unsaved=0, unavailable=0;
        for (var row:rows) {
            String outcome = row.outcome();
            if (outcome==null) continue;
            UUID item = row.item();
            Integer revision = row.revision();
            if (item!=null && !seen.add(item+"/"+revision)) continue;
            boolean readable = row.readable();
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
            if (row.reason()!=null && !"PUBLISHED".equals(outcome)) entry.put("reason", row.reason());
            if (row.sourceId()!=null) entry.put("sourceId", row.sourceId().toString());
            if (readable) entry.put("itemId", item.toString()).put("revision", revision).put("statement", row.statement());
        }
        return result.put("published",published).put("updated",updated).put("merged",merged)
                .put("unsaved",unsaved).put("unavailable",unavailable);
    }

    public JsonNode recent(String owner, boolean activeOnly) {
        var ids=mapper.recent(owner, activeOnly);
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
        mapper.stopImport(owner, id);
        return receipt(owner,id);
    }

    public JsonNode resumeImport(String owner, UUID id) {
        if (!enabled) return json.createObjectNode().put("status","MEMORY_PROCESSING_DISABLED");
        mapper.resumeImport(owner, id);
        return receipt(owner,id);
    }

    public void stopTurnImport(String owner, UUID turn) {
        mapper.stopTurnImport(owner, turn);
    }

    boolean claimed(Job job) {
        return mapper.claimed(job.turn(), job.claim());
    }

    void result(Job job, UUID operation, String source, String outcome, String reason, JsonNode receipt) {
        mapper.recordResult(job.owner(), job.turn(), operation, source, outcome, reason,
                receipt.path("itemId").asString(null), receipt.path("revision").asInt(0));
    }

    public Optional<Job> claim(Set<String> owners) {
        if (!enabled || owners.isEmpty()) return Optional.empty();
        return mapper.claim(owners, UUID.randomUUID());
    }

    void reserveNeighbors(Job job) {
        mapper.reserveNeighbors(job.owner(),job.turn(),job.claim());
    }

    List<Map<String,Object>> observations(Job job) {
        return mapper.observations(job.owner(),job.turn(),job.claim());
    }

    List<Map<String,Object>> previousMessages(Job job) {
        return mapper.previousMessages(job.owner(),job.turn());
    }

    void settleNeighbors(Job job, boolean finished) {
        mapper.settleNeighbors(job.turn(),job.claim(),finished);
    }

    List<Map<String,Object>> affected(Job job) {
        return job.importing() ? List.of() : mapper.affected(job.owner(),job.turn());
    }

    // Include intervening corrections even when their wording has no lexical overlap with this older input.
    List<Map<String, Object>> laterRevisions(Job job) {
        var rows = mapper.laterRevisions(job.owner(), job.turn());
        // These maps are serialized as model input. Preserve explicit nulls for optional columns.
        rows.forEach(row -> row.putIfAbsent("validUntil", null));
        return rows;
    }

    Map<String,Object> speaker(Job job) {
        var rows = mapper.speaker(job.owner(), job.turn());
        if (rows.isEmpty()) return Map.of();
        var speaker = rows.getFirst();
        speaker.putIfAbsent("confirmedName", null);
        speaker.putIfAbsent("changedParticipants", null);
        speaker.putIfAbsent("withdrawnContext", null);
        return speaker;
    }

    List<Map<String,Object>> collaborationRevisions(Job job) {
        var rows = mapper.collaborationRevisions(job.owner(), job.turn());
        rows.forEach(row -> row.putIfAbsent("validUntil", null));
        return rows;
    }

    Optional<JsonNode> prepared(Job job, UUID page, long version) {
        return mapper.prepared(job.turn(), job.claim(), page, version).map(json::readTree);
    }

    boolean prepare(Job job, UUID page, long version, JsonNode analysis) {
        return mapper.prepare(job.turn(), job.claim(), page, version, analysis.toString())==1;
    }


    boolean reuseObservation(Job job) {
        return !job.observed() && !job.importing() && !job.reflecting() && job.reviewKey()==null
                && mapper.reuseObservation(job.owner(),job.turn(),job.claim())==1;
    }

    void reviewedSources(Job job) {
        mapper.reviewedSources(job.claim());
    }

    void recordUsage(Job job,Object usage) {
        mapper.appendUsage(job.turn(),job.claim(),json.writeValueAsString(usage));
    }

    boolean lockClaim(Job job) {
        return mapper.lockClaim(job.turn(), job.claim()) != null;
    }

    void advance(Job job, UUID key, int source, int offset, boolean finished, boolean limited, int proposals, boolean revised) {
        boolean reflect=finished && !job.observed() && !job.reflecting() && (revised || job.nextSource()>0 || job.nextOffset()>0)
                && !affected(job).isEmpty();
        mapper.advance(job.turn(), job.claim(), key, reflect ? 0 : source, reflect ? 0 : offset, finished && !reflect, limited, proposals,reflect);
    }

    void retry(Job job, String reason) {
        if (job.observed()) settleNeighbors(job,false);
        mapper.retry(job.turn(), job.claim(), reason);
    }

    void finishImport(Job job, Range range) {
        if (range!=null) updateRange(job,range,"DONE",null);
        settleImport(job,range==null ? 0 : 1,null);
    }

    void splitImport(Job job, Range range, int middle, String reason) {
        updateRange(job,range,"SPLIT",reason);
        insertRange(job,new Range(range.start(),middle,range.version(),0),"PENDING");
        insertRange(job,new Range(middle,range.end(),range.version(),0),"PENDING");
        settleImport(job,0,reason);
    }

    void pauseImport(Job job,String reason) {
        mapper.pauseImport(job.turn(), job.claim(), reason);
    }

    void retryImport(Job job, Range range, String reason, boolean permanent) {
        boolean exhausted=permanent || !"SNAPSHOT_CHANGED".equals(reason) && range.failures()>=2;
        updateRange(job,range,exhausted ? "FAILED" : "PENDING",reason);
        if (exhausted) {
            settleImport(job,0,reason);
            return;
        }
        mapper.retryImport(job.turn(), job.claim(), reason, "SNAPSHOT_CHANGED".equals(reason) ? 1 : 2*(1<<range.failures()));
    }

    private void settleImport(Job job,int covered,String failure) {
        mapper.settleImport(job.turn(), job.claim(), covered, failure);
    }

    private void updateRange(Job job,Range range,String state,String reason) {
        mapper.updateRange(job.turn(), range.start(), range.end(), state, reason);
    }

    public record Job(UUID turn, UUID claim, String owner, UUID conversation, String provider, String model,
                      String configuration, boolean observed, UUID reviewKey, int nextSource, int nextOffset,String lastFailure,UUID importSource,long queueMillis,boolean reflecting) {
        boolean importing() { return importSource != null; }
    }
}
