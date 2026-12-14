package com.linkmind.channel.archive;

import org.apache.ibatis.annotations.*;
import com.linkmind.channel.ChannelMapper;

import java.util.List;
import java.util.UUID;

@Mapper
public interface ArchiveMapper {
    // The same route resolves recent discussion before admission and explicit reads before and after I/O.
    @Select(ChannelMapper.THREAD_ROUTE + """
        AND NOT EXISTS (SELECT FROM channel_thread h JOIN channel_current_reception r USING(connection_id,thread_id)
                        WHERE h.conversation_id=#{thread} AND r.share='[]'::jsonb)
        """)
    java.util.Optional<ChannelMapper.Connection> externalRoute(String owner,UUID thread);

    @Select(ChannelMapper.THREADS + " AND (conversation_id::text=#{thread} OR thread_id=#{thread})")
    List<ChannelMapper.Thread> targets(String owner,String thread);

    @Select("SELECT h.resource_id FROM channel_history_work h JOIN delegated_work w ON w.id=h.work_id WHERE w.worker_id=#{worker}")
    UUID historyTarget(UUID worker);

    @Select("""
        SELECT tc.receipt::text FROM channel_read r JOIN channel_route c ON c.id=r.connection_id
        JOIN conversation_tool_call tc ON tc.operation_id=r.operation_id AND tc.turn_id=r.turn_id
        JOIN conversation_turn t ON t.id=r.turn_id JOIN conversation m ON m.id=t.conversation_id
        WHERE c.owner_id=#{owner} AND m.owner_id=#{owner} AND t.entry='MAIN' AND r.operation_id=#{id}
            AND tc.state='SUCCEEDED' AND NOT EXISTS(SELECT FROM channel_stale_read s WHERE s.operation_id=r.operation_id)
        """)
    java.util.Optional<String> source(String owner,UUID id);

    @Select("""
        SELECT EXISTS (SELECT FROM channel_read r JOIN conversation_tool_call t USING(operation_id)
          CROSS JOIN LATERAL jsonb_array_elements(t.receipt->'items') i
          WHERE r.turn_id=#{turn} AND r.connection_id=#{connection} AND r.resource_id IS NOT DISTINCT FROM CAST(#{resource} AS uuid) AND NOT r.invalidated AND r.grant_version=#{version}
            AND t.state='SUCCEEDED' AND t.tool='read_channel' AND t.receipt->>'album'='true'
            AND i->>'id'=#{post} AND i->>'kind'='images' AND (i->>'mediaCount')::int>#{index})
        """)
    boolean albumPhoto(UUID turn,UUID connection,UUID resource,long version,String post,int index);

    @Insert("""
        INSERT INTO channel_read(operation_id,turn_id,connection_id,grant_version,resource_id,subscription_id)
        VALUES(#{op},#{turn},#{connection},#{version},#{resource},#{watch})
        """)
    void record(UUID op,UUID turn,UUID connection,long version,UUID resource,UUID watch);

    @Insert("""
        INSERT INTO channel_read_source(operation_id,thread_id,message_id)
        SELECT #{op},item->>'threadId',item->>'id' FROM jsonb_array_elements(CAST(#{items} AS jsonb)) item
        WHERE item->>'threadId' IS NOT NULL AND item->>'id' IS NOT NULL ON CONFLICT DO NOTHING
        """)
    void sources(UUID op,String items);

    @Insert("""
        INSERT INTO channel_source_change(connection_id,thread_id,message_id,event_cursor)
        VALUES (#{connection},#{thread},#{id},#{cursor})
        ON CONFLICT(connection_id,thread_id,message_id) DO UPDATE SET event_cursor=excluded.event_cursor
        """)
    void changed(UUID connection,String thread,String id,long cursor);

    @Select("""
        SELECT EXISTS (SELECT FROM channel_source_change x
            JOIN jsonb_array_elements(CAST(#{items} AS jsonb)) item
                ON x.thread_id=item->>'threadId' AND (x.message_id='' OR x.message_id=item->>'id')
            WHERE x.connection_id=#{binding} AND x.event_cursor>#{cursor})
        """)
    boolean changedSince(UUID binding,long cursor,String items);

    @Update("""
        UPDATE channel_read r SET invalidated=true FROM channel_read_source s
        WHERE r.operation_id=s.operation_id AND r.connection_id=#{connection}
          AND s.thread_id=#{thread} AND (#{id}='' OR s.message_id=#{id})
        """)
    void invalidate(UUID connection,String thread,String id);

    @Select("""
        SELECT s.id FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
        JOIN conversation m ON m.id=w.main_id AND m.fixture_tools_version=w.grant_version
        WHERE w.worker_id=#{worker} AND s.conversation_id=#{resource} AND w.state='ACTIVE'
        """)
    UUID subscription(UUID worker,UUID resource);

    @Select("""
        SELECT EXISTS (SELECT FROM channel_thread r JOIN channel_route c ON c.id=r.connection_id
          WHERE r.owner_id=#{owner} AND r.connection_id=#{connection} AND (r.history_allowed OR (r.explore AND #{entry}='MAIN') OR (c.archive_read AND #{entry}<>'EXTERNAL'))
            AND (#{entry}='MAIN' OR (#{entry}='EXTERNAL' AND r.conversation_id=#{conversation})
              OR EXISTS (SELECT FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
                        WHERE s.conversation_id=r.conversation_id AND w.worker_id=#{conversation})))
        """)
    boolean available(String owner,UUID connection,String entry,UUID conversation);
}
