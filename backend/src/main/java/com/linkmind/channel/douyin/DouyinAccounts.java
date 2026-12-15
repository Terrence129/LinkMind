package com.linkmind.channel.douyin;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;

import java.util.UUID;

@Mapper
interface DouyinAccounts {
    @Select("SELECT douyin_background FROM channel_connection WHERE id=#{id} AND selected AND application='douyin'")
    Boolean background(UUID id);

    @Update("""
        UPDATE channel_connection SET douyin_background=#{enabled}
        WHERE id=#{id} AND owner_id=#{owner} AND selected AND application='douyin' AND version=#{version}
        """)
    int backgroundChoice(UUID id,String owner,long version,boolean enabled);

    @Update("""
        UPDATE channel_event SET send_state='FAILED',send_detail=#{detail},recent_messages=NULL,quoted_text=NULL
        WHERE id=#{id} AND send_state='QUEUED'
        """)
    void blocked(UUID id,String detail);

    record Replies(java.time.OffsetDateTime latest,int accepted,int failed,int uncertain) {}

    @Select("""
        SELECT max(decision_at) AS latest,
               count(*) FILTER (WHERE send_state='ACCEPTED')::int AS accepted,
               count(*) FILTER (WHERE send_state='FAILED')::int AS failed,
               count(*) FILTER (WHERE send_state IN ('DISPATCHED','UNKNOWN'))::int AS uncertain
        FROM channel_event
        WHERE connection_id=#{id} AND owner_id=#{owner} AND decision_at >= now()-interval '24 hours'
          AND send_state IS NOT NULL AND send_state <> 'CANCELLED'
        """)
    Replies replies(String owner,UUID id);

    record Checkpoint(String thread,String anchor) {}

    // Only reuse a prior message ID as a boundary. Current grants alone authorize the read.
    @Select("""
        SELECT h.thread_id AS thread, (
            SELECT e.message_id FROM channel_event e
            WHERE e.connection_id=c.id AND e.thread_id=h.thread_id
            ORDER BY e.received_at DESC,e.id DESC LIMIT 1
        ) AS anchor
        FROM channel_route c JOIN channel_thread h ON h.connection_id=c.id
        WHERE c.id=#{connection} AND c.owner_id=#{owner} AND c.version=#{revision}
          AND c.application='douyin' AND c.enabled AND h.available AND h.history_allowed
        ORDER BY h.thread_id
        """)
    java.util.List<Checkpoint> checkpoints(String owner,UUID connection,long revision);

    // Browsing the account grants no model access or delivery authority.
    @Insert("""
            INSERT INTO channel_connection(id,owner_id,account_id,own_username,application,label,
                enabled,selected,version,cursor,provider,model,can_initiate,receive_replies,record_memory,reply_search)
            VALUES (#{id},#{owner},#{account},#{identity},'douyin','抖音',false,true,1,0,'','',false,false,false,false)
            ON CONFLICT DO NOTHING
            """)
    int bind(UUID id, String owner, String account, String identity);

    @Update("""
            UPDATE conversation_notice SET state='CANCELLED',version=version+1
            WHERE connection_id=#{id} AND state IN ('REVIEW','QUESTION','RUNNING','READY')
            """)
    void cancelNotices(UUID id);

    @Update("""
            UPDATE channel_connection SET selected=false,enabled=false,douyin_background=false,version=version+1,unbound_at=now()
            WHERE owner_id=#{owner} AND id=#{id} AND application='douyin' AND selected AND version=#{version}
            """)
    int unbind(String owner, UUID id, long version);
}
