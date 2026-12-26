package com.linkmind.conversation.usage;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
interface UsageMapper {
    record Window(String owner, OffsetDateTime start, OffsetDateTime end, String entry) {}
    record Group(String entry, String provider, String model, UUID work, String title, long calls, long retries,
                 long summaries, Long input, Long output, Long cached, long missingUsage, long unpriced, String usd) {}
    record Call(UUID turn, int sequence, OffsetDateTime started, String purpose, Integer retryOf, boolean finished,
                String effort, Long input, Long output, Long cached, String usd, String inputRate, String outputRate,
                String cacheRate, Integer longInput) {}

    // A request is keyed by turn and sequence. Never join messages, receipts or work inputs here.
    // Visibility of work titles follows WorkService.workItems and InputGuard.validGrant.
    String CALLS = """
            WITH requests AS (
                SELECT t.entry, t.provider, t.model, w.id AS work, work_safe_title(w.accepted_operation,w.title) AS title, t.configuration,
                       m.turn_id, m.sequence, m.started_at, m.purpose, m.retry_of, m.finished_at, m.estimated_cost,
                       coalesce(m.usage->>'input_tokens',m.usage->>'prompt_tokens') AS sent,
                       coalesce(m.usage->>'output_tokens',m.usage->>'completion_tokens') AS received,
                       coalesce(m.usage#>>'{input_tokens_details,cached_tokens}',m.usage->>'prompt_cache_hit_tokens',
                                m.usage#>>'{prompt_tokens_details,cached_tokens}') AS hits
                FROM conversation_available c
                JOIN conversation_turn t ON t.conversation_id=c.id
                JOIN conversation_model_call m ON m.turn_id=t.id
                LEFT JOIN delegated_work w ON w.worker_id=c.id AND EXISTS (
                    SELECT FROM conversation_available parent WHERE parent.id=w.main_id
                      AND parent.owner_id=c.owner_id AND parent.fixture_tools_version=w.grant_version)
                WHERE c.owner_id=#{window.owner} AND m.started_at>=#{window.start} AND m.started_at<#{window.end}
                  AND (#{window.entry}='' OR t.entry=#{window.entry})
            ), calls AS (
                SELECT requests.*,
                       CASE WHEN sent ~ '^[0-9]{1,12}$' THEN sent::bigint END AS input,
                       CASE WHEN received ~ '^[0-9]{1,12}$' THEN received::bigint END AS output,
                       CASE WHEN hits ~ '^[0-9]{1,12}$' THEN hits::bigint END AS cached
                FROM requests
            )
            """;

    @Options(timeout=5)
    @Select(CALLS + """
            SELECT entry, provider, model, work, title, count(*) AS calls,
                   count(*) FILTER (WHERE retry_of IS NOT NULL OR purpose='RETRY') AS retries,
                   count(*) FILTER (WHERE purpose='SUMMARY') AS summaries,
                   sum(input)::bigint AS input, sum(output)::bigint AS output,
                   (sum(cached) FILTER (WHERE cached<=input))::bigint AS cached,
                   count(*) FILTER (WHERE input IS NULL OR output IS NULL) AS missing_usage,
                   count(*) FILTER (WHERE estimated_cost IS NULL) AS unpriced, sum(estimated_cost)::text AS usd
            FROM calls
            GROUP BY GROUPING SETS ((),(entry,provider,model,work,title))
            ORDER BY grouping(entry) DESC, count(*) DESC, entry, provider, model, work
            """)
    List<Group> summary(@Param("window") Window window);

    @Options(timeout=5)
    @Select(CALLS + """
            SELECT turn_id, sequence, started_at, purpose, retry_of, finished_at IS NOT NULL AS finished,
                   configuration->>'reasoningEffort' AS effort, input, output,
                   CASE WHEN cached<=input THEN cached END AS cached,
                   estimated_cost::text AS usd, configuration#>>'{capacity,inputPerMillion}' AS input_rate,
                   configuration#>>'{capacity,outputPerMillion}' AS output_rate,
                   configuration#>>'{capacity,cachedInputPerMillion}' AS cache_rate,
                   (configuration#>>'{capacity,longInput}')::integer AS long_input
            FROM calls
            WHERE provider=#{provider} AND model=#{model} AND work IS NOT DISTINCT FROM #{work,jdbcType=OTHER}
              AND (CAST(#{before} AS timestamptz) IS NULL OR (started_at,turn_id,sequence)<(#{before},#{turn},#{sequence}))
            ORDER BY started_at DESC,turn_id DESC,sequence DESC LIMIT #{limit}
            """)
    List<Call> calls(Window window, String provider, String model, UUID work,
                     OffsetDateTime before, UUID turn, Integer sequence, int limit);
}
