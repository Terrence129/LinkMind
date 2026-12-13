package com.linkmind.channel.archive;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** One work item reads one immutable interval. The adapter cursor never belongs to the model. */
@Mapper
public interface HistoryWork {
    record Progress(UUID work, String thread, OffsetDateTime fromTime, OffsetDateTime untilTime,
                    int batches, long messages, boolean partial, boolean finished, boolean pending,
                    String cursor, String note) {}

    @Insert("""
        INSERT INTO channel_history_work(work_id,connection_id,version,resource_id,from_time,until_time)
        VALUES(#{id},#{g.binding},#{g.connection.version},#{g.resource},#{g.query.from},#{g.query.until})
        """)
    void bind(UUID id, ArchiveTools.Grant g);

    @Select("""
        SELECT t.receipt::text FROM channel_history_batch b JOIN conversation_tool_call t USING(operation_id)
        WHERE b.work_id=#{work} AND b.note IS NULL AND t.state='SUCCEEDED'
        """)
    String pending(UUID work);

    // Keep the validity check scoped to each requested worker, even for large lists.
    @Select("""
        SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{workers} AS jsonb)) requested
        WHERE (SELECT true FROM channel_history_invalid WHERE worker_id=requested.value::uuid LIMIT 1) IS TRUE
        """)
    Set<UUID> invalidWorkers(String workers);

    @Select("SELECT NOT EXISTS(SELECT FROM channel_history_invalid WHERE worker_id=#{worker})")
    boolean current(UUID worker);

    @Select("""
        <script>
        SELECT h.work_id,r.thread_id,h.from_time,h.until_time,
               count(b.sequence)::int AS batches,coalesce(sum(b.reviewed),0) AS messages,
               coalesce(bool_or(b.partial),false) AS partial,
               bool_or(b.next_cursor IS NULL AND b.note IS NOT NULL) AS finished,
               bool_or(b.operation_id IS NOT NULL AND b.note IS NULL) AS pending,
               (SELECT next_cursor FROM channel_history_batch WHERE work_id=h.work_id AND note IS NOT NULL ORDER BY sequence DESC LIMIT 1),
               (SELECT note FROM channel_history_batch WHERE work_id=h.work_id AND note IS NOT NULL ORDER BY sequence DESC LIMIT 1)
        FROM channel_history_work h JOIN delegated_work w ON w.id=h.work_id
        JOIN channel_resource r ON r.conversation_id=h.resource_id
        LEFT JOIN channel_history_batch b ON b.work_id=w.id
        WHERE w.worker_id IN <foreach collection="list" item="id" open="(" separator="," close=")">#{id}</foreach>
        GROUP BY h.work_id,r.thread_id
        </script>
        """)
    @MapKey("work")
    Map<UUID, Progress> progressByWork(List<UUID> workers);

    default Optional<Progress> progress(UUID worker) {
        return progressByWork(List.of(worker)).values().stream().findFirst();
    }

    @Select("""
        SELECT EXISTS(SELECT FROM channel_history_batch b JOIN channel_read_source s USING(operation_id)
                       WHERE b.work_id=#{work} AND s.message_id=#{message})
        """)
    boolean inRange(UUID work, String message);

    @Select("""
        SELECT EXISTS(SELECT FROM channel_history_batch WHERE work_id=#{work} AND next_cursor=#{cursor})
        """)
    boolean seen(UUID work, String cursor);

    @Select("""
        SELECT EXISTS(SELECT FROM channel_history_batch b JOIN conversation_tool_call t USING(operation_id)
            WHERE b.work_id=#{work} AND b.sequence=1 AND t.receipt->>'asOfEventCursor' IS DISTINCT FROM CAST(#{snapshot} AS text))
        """)
    boolean snapshotChanged(UUID work,String snapshot);

    @Select("""
        SELECT s.message_id FROM channel_history_batch b JOIN channel_read_source s USING(operation_id)
        WHERE b.work_id=#{work} AND s.message_id IN (SELECT jsonb_array_elements_text(CAST(#{ids} AS jsonb)))
        """)
    java.util.List<String> duplicates(UUID work, String ids);

    @Insert("""
        INSERT INTO channel_history_batch(work_id,sequence,operation_id,next_cursor,partial,reviewed)
        VALUES(#{p.work},#{p.batches}+1,#{op},#{cursor},#{partial},#{size})
        """)
    void record(Progress p, UUID op, String cursor, boolean partial, int size);

    @Update("""
        UPDATE channel_history_batch b SET note=#{note}
        WHERE b.work_id=#{work} AND b.note IS NULL AND EXISTS(
          SELECT FROM channel_read r JOIN conversation_tool_call t USING(operation_id)
          WHERE r.turn_id=#{turn} AND t.state='SUCCEEDED' AND t.receipt->>'batch'=b.sequence::text)
        """)
    int checkpoint(UUID work, UUID turn, String note);
}
