package com.linkmind.channel.telegram;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
interface TelegramStore {
    @Update("UPDATE conversation_notice SET state='CANCELLED',version=version+1 WHERE connection_id=#{id} AND state IN ('REVIEW','QUESTION','RUNNING','READY')")
    void cancelNotices(UUID id);
    @Insert("""
        INSERT INTO channel_connection(id,owner_id,account_id,own_username,application,label,
            enabled,selected,version,cursor,provider,model,can_initiate,receive_replies,record_memory,reply_search)
        VALUES (#{id},#{owner},#{bot},#{username},'telegram','Telegram',false,true,1,0,'','',false,false,false,false)
        ON CONFLICT DO NOTHING
        """)
    int bind(UUID id,String owner,String bot,String username);

    @Insert("INSERT INTO telegram_bot(connection_id,ciphertext) VALUES (#{id},#{cipher})")
    void save(UUID id,String cipher);

    @Update("""
        UPDATE channel_connection SET enabled=false,selected=false,version=version+1,unbound_at=now()
        WHERE id=#{id} AND owner_id=#{owner} AND application='telegram' AND selected AND NOT enabled AND version=#{version}
        """)
    int unbind(UUID id,String owner,long version);

    @Update("UPDATE telegram_bot SET ciphertext='',lease=NULL WHERE connection_id=#{id}")
    void forget(UUID id);

    @Select("SELECT ciphertext FROM telegram_bot WHERE connection_id=#{id}")
    String cipher(UUID id);

    @Select("SELECT status FROM telegram_bot WHERE connection_id=#{id}")
    String status(UUID id);

    @Select("SELECT owner_id FROM channel_route WHERE application='telegram' AND enabled")
    List<String> active();

    record Cursor(long position,OffsetDateTime grantsFrom) {}

    @Select(value="""
        UPDATE telegram_bot SET lease=#{lease},lease_until=now()+interval '40 seconds'
        WHERE connection_id=#{id} AND (lease_until IS NULL OR lease_until<now())
        RETURNING CASE WHEN updated_at<now()-interval '6 days' THEN 0 ELSE next_update END AS position, grants_from
        """,affectData=true)
    Cursor acquire(UUID id,UUID lease);

    @Update("""
        UPDATE telegram_bot SET next_update=#{next},updated_at=now()
        WHERE connection_id=#{id} AND lease=#{lease} AND lease_until>now()
        """)
    int progress(UUID id,UUID lease,long next);

    @Update("""
        UPDATE telegram_bot SET lease=NULL,lease_until=now()+make_interval(secs => #{delay}),status=#{status}
        WHERE connection_id=#{id} AND lease=#{lease}
        """)
    void release(UUID id,UUID lease,String status,int delay);

    record Row(String thread,long id,String sender,String name,String text,OffsetDateTime sent,boolean outgoing,
               String media,String file,String context) {}
    @Insert("""
        INSERT INTO telegram_message VALUES (#{id},#{r.thread},#{r.id},#{r.sender},#{r.name},#{r.text},#{r.sent},#{r.outgoing},#{r.media},#{r.file},#{r.context})
        ON CONFLICT DO NOTHING
        """)
    int add(UUID id,Row r);

    @Delete("DELETE FROM telegram_message WHERE connection_id=#{id} AND thread_id=#{thread} AND message_id=#{message}")
    void invalidate(UUID id,String thread,long message);

    // Discard embedded previews and invalidate pending turns that relied on the previous text.
    @Select(value="""
        UPDATE telegram_message SET reply_context=NULL
        WHERE connection_id=#{id} AND thread_id=#{thread} AND reply_context IS NOT NULL
          AND reply_context::jsonb #>> '{reply,serverId}'=#{original}
        RETURNING message_id::text
        """,affectData=true)
    List<String> detachReplies(UUID id,String thread,String original);

    String FIELDS="thread_id AS thread,message_id AS id,sender,display_name AS name,body AS text,sent_at AS sent,outgoing,media_kind AS media,file_id AS file,reply_context AS context";
    @Select("SELECT "+FIELDS+" FROM telegram_message WHERE connection_id=#{id} AND thread_id=#{thread} AND message_id=#{message}")
    Row message(UUID id,String thread,long message);

    @Select("SELECT "+FIELDS+" FROM telegram_message WHERE connection_id=#{id} AND thread_id=#{thread} AND message_id<#{before} ORDER BY message_id DESC LIMIT 51")
    List<Row> page(UUID id,String thread,long before);

    @Select("SELECT EXISTS(SELECT FROM telegram_message WHERE connection_id=#{id} AND thread_id=#{thread} AND sender=#{user})")
    boolean seen(UUID id,String thread,String user);

    @Select("SELECT DISTINCT ON(thread_id) "+FIELDS+" FROM telegram_message WHERE connection_id=#{id} ORDER BY thread_id,message_id DESC")
    List<Row> latest(UUID id);

    @Select("SELECT thread_id AS thread,message_id AS id FROM telegram_message WHERE connection_id=#{id} AND NOT outgoing ORDER BY sent_at DESC LIMIT 1000")
    List<Incoming> incoming(UUID id);
    record Incoming(String thread,long id) {}

    @Select("SELECT thread_id FROM channel_thread WHERE connection_id=#{id} AND split_part(thread_id,':',1)=#{chat}")
    java.util.Set<String> groupThreads(UUID id,String chat);
}
