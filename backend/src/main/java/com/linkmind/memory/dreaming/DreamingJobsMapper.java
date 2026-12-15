package com.linkmind.memory.dreaming;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
public interface DreamingJobsMapper {
    int enqueue(@Param("turn") UUID turn);

    int enqueueOrganization(String owner, UUID turn, UUID item, int revision);

    boolean hasRanges(@Param("turn") UUID turn);

    int insertRange(UUID turn, int start, int end, String version, String state);

    Optional<DreamingJobs.Range> nextRange(@Param("turn") UUID turn);

    int startImport(String owner, UUID turn, UUID source, UUID operation);

    List<UUID> importIds(String owner, UUID turn, UUID source);

    List<ImportRow> receipt(String owner, UUID id);

    List<UUID> recent(String owner, boolean activeOnly);

    int stopImport(String owner, UUID id);

    int resumeImport(String owner, UUID id);

    int stopTurnImport(String owner, UUID turn);

    boolean claimed(UUID turn, UUID claim);

    int recordResult(String owner, UUID turn, UUID operation, String source, String outcome, String reason,
                     String item, int revision);

    Optional<DreamingJobs.Job> claim(Set<String> owners, UUID claim);

    int reserveNeighbors(String owner, UUID turn, UUID claim);

    List<Map<String,Object>> observations(String owner, UUID turn, UUID claim);

    List<Map<String,Object>> previousMessages(String owner,UUID turn);

    int settleNeighbors(UUID turn, UUID claim, boolean finished);

    List<Map<String,Object>> affected(String owner,UUID turn);

    List<Map<String,Object>> laterRevisions(String owner, UUID turn);

    List<Map<String,Object>> speaker(String owner, UUID event);

    List<Map<String,Object>> collaborationRevisions(String owner, UUID event);

    Optional<String> prepared(UUID turn, UUID claim, UUID page, long version);

    int prepare(UUID turn, UUID claim, UUID page, long version, String analysis);

    Integer lockClaim(UUID turn, UUID claim);

    int reuseObservation(String owner, UUID turn, UUID claim);

    int reviewedSources(UUID claim);

    int appendUsage(UUID turn, UUID claim, String usage);

    int advance(UUID turn, UUID claim, UUID key, int source, int offset, boolean finished, boolean limited,
                int proposals, boolean reflect);

    int retry(UUID turn, UUID claim, String reason);

    int pauseImport(UUID turn, UUID claim, String reason);

    int retryImport(UUID turn, UUID claim, String reason, int delay);

    int settleImport(UUID turn, UUID claim, int covered, String failure);

    int updateRange(UUID turn, int lo, int hi, String state, String reason);

    record ImportRow(String status, UUID source, int reviewedPages, int retries, boolean sourceAvailable,
                     long done, long todo, long failed, long planned, boolean claimed, boolean prepared,
                     String lastFailure, String lastRetryReason, String outcome, UUID item, Integer revision,
                     boolean readable, String reason, UUID sourceId, String statement) {}
}
