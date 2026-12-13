package com.linkmind.channel;

import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Ordered media arrivals, scoped to the connection and the original subscription set. */
@Mapper
public interface ChannelAudio {
    record Arrival(UUID connection,String thread,String message,String sender,String server,long version,long cursor,
                   String trigger,String watches,boolean spoken,int attempts,java.time.OffsetDateTime recordedAt) {}
    record Source(String digest,String transcript,String server) {}

    @Insert("""
        INSERT INTO channel_audio(connection_id,thread_id,message_id,sender_id,server_id,grant_version,cursor,
                                  trigger_kind,watches,spoken,recorded_at)
        VALUES(#{connection},#{thread},#{message},#{sender},#{server},#{version},#{cursor},#{trigger},#{watches},#{spoken},#{recordedAt})
        ON CONFLICT DO NOTHING
        """)
    void register(Arrival arrival);

    @Select("SELECT EXISTS(SELECT FROM channel_audio WHERE connection_id=#{connection} AND thread_id=#{thread} AND state='WAITING')")
    boolean waiting(UUID connection,String thread);

    @Select("""
        SELECT a.connection_id,a.thread_id,a.message_id,a.sender_id,a.server_id,a.grant_version,a.cursor,a.trigger_kind,
               a.watches,a.spoken,a.attempts,a.recorded_at FROM channel_audio a JOIN channel_route c ON a.connection_id=c.id
        WHERE c.owner_id=#{owner} AND c.id=#{connection} AND a.state='WAITING' AND a.retry_at<=now()
        AND NOT EXISTS(SELECT FROM channel_audio b WHERE b.connection_id=c.id AND b.thread_id=a.thread_id
                        AND b.state='WAITING' AND b.cursor<a.cursor)
        ORDER BY a.cursor LIMIT 12
        """)
    List<Arrival> pending(String owner,UUID connection);

    @Update("""
        UPDATE channel_audio SET attempts=attempts+1,retry_at=now()+interval '90 seconds'
        WHERE connection_id=#{connection} AND message_id=#{message} AND thread_id=#{thread}
          AND state='WAITING' AND retry_at<=now() AND attempts=#{attempts}
        """)
    int claim(Arrival arrival);

    @Update("""
        UPDATE channel_audio SET state=#{state},retry_at=now()+interval '3 seconds',digest=#{digest},
               transcript=#{text},event_id=#{event}
        WHERE connection_id=#{a.connection} AND thread_id=#{a.thread} AND message_id=#{a.message}
          AND state='WAITING' AND attempts=#{a.attempts}+1
        """)
    int finish(Arrival a,String state,String digest,String text,UUID event);

    @Update("""
        UPDATE channel_audio SET state='CANCELLED',transcript=NULL
        WHERE connection_id=#{connection} AND thread_id=#{thread}
          AND (message_id=#{id} OR server_id=#{id} OR #{id}='')
        """)
    void invalidate(UUID connection,String thread,String id);

    @Select("""
        SELECT digest,transcript,server_id FROM channel_audio a JOIN channel_route c ON a.connection_id=c.id
        WHERE c.owner_id=#{owner} AND c.id=#{connection} AND a.thread_id=#{thread} AND a.message_id=#{message} AND a.spoken
          AND a.state='DONE' AND c.version=a.grant_version AND c.media_read
        """)
    Optional<Source> source(String owner,UUID connection,String thread,String message);
}
