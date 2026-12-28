package com.linkmind.channel.archive;

import org.apache.ibatis.annotations.*;
import com.linkmind.channel.ChannelMapper;

import java.util.List;
import java.util.UUID;

@Mapper
public interface ArchiveMapper {
    record Contact(String thread,String title,UUID profile,String body,boolean learnSnapshots) {}

    @Select("""
        SELECT h.thread_id,r.title,prior.id,prior.body,coalesce(s.learn_snapshots,false)
        FROM channel_memory_scope h JOIN channel_resource r ON r.conversation_id=h.conversation_id
        LEFT JOIN social_exploration s ON s.owner_id=h.owner_id
        LEFT JOIN LATERAL (
            SELECT e.id,e.body FROM memory_social_feed f JOIN memory_social_event e ON f.id=e.feed_id
            WHERE f.owner_id=h.owner_id AND f.matter_id=h.conversation_id AND f.active
              AND e.channel_input->>'observation'='PROFILE'
            ORDER BY e.occurred_at DESC LIMIT 1
        ) prior ON true
        WHERE h.owner_id=#{c.ownerId} AND h.connection_id=#{c.id} AND h.version=#{c.version}
          AND h.conversation_id=#{resource} AND r.kind='direct' AND r.explore AND h.observed_since IS NOT NULL
        """)
    java.util.Optional<Contact> observableContact(ChannelMapper.Connection c, UUID resource);

    record Received(UUID connection,long version,UUID resource,String thread,String message,String sender,boolean current,boolean image) {}

    // Only image-only messages can be revisited without history access from a later turn.
    @Select("""
        SELECT c.id,c.version,h.conversation_id,i.thread_id,i.message_id,i.sender_id,i.id=e.id AS current_message,i.image_cursor IS NOT NULL AS image_only
        FROM channel_event e JOIN channel_route c ON c.id=e.connection_id AND c.owner_id=#{owner}
        JOIN channel_thread h ON h.connection_id=c.id AND h.thread_id=e.thread_id
        JOIN channel_event i ON i.connection_id=c.id AND i.thread_id=e.thread_id AND i.owner_turn=e.owner_turn
        JOIN channel_active_turn a ON a.id=i.turn_id AND a.owner_id=c.owner_id
        WHERE (e.turn_id=#{turn} OR e.id=(SELECT event_id FROM channel_owner_origin WHERE turn_id=#{turn} AND initial))
          AND c.enabled AND c.media_read AND c.version=e.grant_version AND h.available
          AND e.send_state IS DISTINCT FROM 'CANCELLED' AND NOT channel_limited_contact(e.turn_id)
          AND i.grant_version=e.grant_version AND (i.image_cursor IS NOT NULL OR (i.id=e.id AND i.attachment_cursor IS NOT NULL))
          AND i.received_at<=e.received_at AND i.send_state IS DISTINCT FROM 'CANCELLED'
          AND (i.id=e.id OR (i.received_at<e.received_at AND i.decision IS DISTINCT FROM 'OBSERVE'
              AND i.reception_id IS NOT DISTINCT FROM e.reception_id
              AND (e.turn_id<>#{turn} OR NOT EXISTS(SELECT FROM channel_owner_origin o WHERE o.event_id=i.id))))
          AND NOT EXISTS (SELECT FROM channel_source_change x WHERE x.connection_id=c.id AND x.thread_id=i.thread_id
              AND x.message_id IN ('',i.message_id) AND x.event_cursor>coalesce(i.image_cursor,i.attachment_cursor))
          AND (CAST(#{message} AS text) IS NULL OR i.message_id=#{message})
        ORDER BY i.received_at DESC LIMIT 10
        """)
    List<Received> receivedMedia(String owner,UUID turn,String message);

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
            AND i->>'author'=#{author} AND i->>'id'=#{post} AND i->>'kind'='images' AND (i->>'mediaCount')::int>#{index})
        """)
    boolean albumPhoto(UUID turn,UUID connection,UUID resource,long version,String author,String post,int index);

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
            AND s.bound_version IS NULL
        """)
    UUID subscription(UUID worker,UUID resource);

    @Select("""
        SELECT EXISTS (SELECT FROM channel_thread r JOIN channel_route c ON c.id=r.connection_id
          WHERE r.owner_id=#{owner} AND r.connection_id=#{connection} AND (r.history_allowed OR (r.explore AND #{entry}='MAIN') OR (c.archive_read AND #{entry}<>'EXTERNAL'))
            AND (#{entry}='MAIN' OR (#{entry}='EXTERNAL' AND r.conversation_id=#{conversation})
              OR EXISTS (SELECT FROM channel_subscription s JOIN delegated_work w ON w.id=s.work_id
                        WHERE s.conversation_id=r.conversation_id AND w.worker_id=#{conversation}
                            AND s.bound_version IS NULL)))
        """)
    boolean available(String owner,UUID connection,String entry,UUID conversation);
}
