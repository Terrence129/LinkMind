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

    int enqueueOrganization(@Param("owner") String owner, @Param("turn") UUID turn, @Param("item") UUID item,
                            @Param("revision") int revision);

    boolean hasRanges(@Param("turn") UUID turn);

    int insertRange(@Param("turn") UUID turn, @Param("start") int start, @Param("end") int end,
                    @Param("version") String version, @Param("state") String state);

    Optional<DreamingJobs.Range> nextRange(@Param("turn") UUID turn);

    int startImport(@Param("owner") String owner, @Param("turn") UUID turn, @Param("source") UUID source,
                    @Param("operation") UUID operation);

    List<UUID> importIds(@Param("owner") String owner, @Param("turn") UUID turn, @Param("source") UUID source);

    List<ImportRow> receipt(@Param("owner") String owner, @Param("id") UUID id);

    List<UUID> recent(@Param("owner") String owner, @Param("activeOnly") boolean activeOnly);

    int stopImport(@Param("owner") String owner, @Param("id") UUID id);

    int resumeImport(@Param("owner") String owner, @Param("id") UUID id);

    int stopTurnImport(@Param("owner") String owner, @Param("turn") UUID turn);

    boolean claimed(@Param("turn") UUID turn, @Param("claim") UUID claim);

    int recordResult(@Param("owner") String owner, @Param("turn") UUID turn, @Param("operation") UUID operation,
                     @Param("source") String source, @Param("outcome") String outcome,
                     @Param("reason") String reason, @Param("item") String item, @Param("revision") int revision);

    Optional<DreamingJobs.Job> claim(@Param("owners") Set<String> owners, @Param("claim") UUID claim);

    List<Map<String,Object>> laterRevisions(@Param("owner") String owner, @Param("turn") UUID turn);

    List<Map<String,Object>> speaker(@Param("owner") String owner, @Param("event") UUID event);

    List<Map<String,Object>> collaborationRevisions(@Param("owner") String owner, @Param("event") UUID event);

    Optional<String> prepared(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("page") UUID page,
                              @Param("version") long version);

    int prepare(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("page") UUID page,
                @Param("version") long version, @Param("analysis") String analysis);

    Integer lockClaim(@Param("turn") UUID turn, @Param("claim") UUID claim);

    int advance(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("key") UUID key,
                @Param("source") int source, @Param("offset") int offset, @Param("finished") boolean finished,
                @Param("limited") boolean limited, @Param("proposals") int proposals, @Param("usage") String usage);

    int retry(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("reason") String reason);

    int pauseImport(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("reason") String reason);

    int retryImport(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("reason") String reason,
                    @Param("delay") int delay);

    int settleImport(@Param("turn") UUID turn, @Param("claim") UUID claim, @Param("covered") int covered,
                     @Param("usage") String usage, @Param("failure") String failure);

    int updateRange(@Param("turn") UUID turn, @Param("lo") int lo, @Param("hi") int hi,
                    @Param("state") String state, @Param("reason") String reason);

    record ImportRow(String status, UUID source, int reviewedPages, int retries, boolean sourceAvailable,
                     long done, long todo, long failed, long planned, boolean claimed, boolean prepared,
                     String lastFailure, String lastRetryReason, String outcome, UUID item, Integer revision,
                     boolean readable, String reason, UUID sourceId, String statement) {}
}
