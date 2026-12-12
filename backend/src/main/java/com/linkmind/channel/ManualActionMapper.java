package com.linkmind.channel;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Optional;
import java.util.UUID;

@Mapper
public interface ManualActionMapper {
    @Insert("""
            INSERT INTO channel_manual_action(id,connection_id,source,target,composition,state)
            SELECT #{id},c.id,#{source},#{target},CAST(#{composition} AS jsonb),'DISPATCHED'
            FROM channel_route c
            JOIN channel_thread s ON s.connection_id=c.id AND s.conversation_id=#{source} AND s.available
            JOIN channel_thread t ON t.connection_id=c.id AND t.conversation_id=#{target} AND t.available
            WHERE c.id=#{account.id} AND c.owner_id=#{account.ownerId} AND c.application=#{account.application}
              AND c.account_id=#{account.accountId} AND c.own_username=#{account.ownUsername} AND c.version=#{account.version}
            ON CONFLICT DO NOTHING
            """)
    int claim(UUID id, ChannelMapper.Connection account, UUID source, UUID target, String composition);

    record Action(String target, String composition, String state, String sendId, String serverId, String evidence) {}

    @Select("""
            SELECT t.thread_id AS target,a.composition::text,a.state,a.send_id,a.server_id,a.evidence::text
            FROM channel_manual_action a JOIN channel_route c ON c.id=a.connection_id
            JOIN channel_thread t ON t.conversation_id=a.target AND t.connection_id=c.id
            WHERE c.owner_id=#{owner} AND a.source=#{source} AND a.id=#{id}
            """)
    Optional<Action> find(String owner, UUID source, UUID id);

    @Update("""
            UPDATE channel_manual_action SET state=#{state},send_id=coalesce(send_id,#{send}),
                server_id=coalesce(#{server},server_id),evidence=coalesce(CAST(#{evidence} AS jsonb),evidence)
            WHERE id=#{id} AND state IN ('DISPATCHED','UNKNOWN')
              AND (send_id IS NULL OR CAST(#{send} AS text) IS NULL OR send_id=#{send})
            """)
    void finish(UUID id, String state, String send, String server, String evidence);
}
