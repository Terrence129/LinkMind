package com.linkmind.channel.clawbot;

import org.apache.ibatis.annotations.*;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Mapper
interface ClawBotStore {
    @Insert("""
        INSERT INTO clawbot_login VALUES (#{owner},#{attempt},#{cipher},#{origin},clock_timestamp()+interval '5 minutes')
        ON CONFLICT (owner_id) DO UPDATE SET attempt=excluded.attempt,qr_cipher=excluded.qr_cipher,
            origin=excluded.origin,expires_at=excluded.expires_at
        """)
    void begin(String owner,UUID attempt,String cipher,String origin);

    record Login(String cipher,String origin) {}
    @Select("SELECT qr_cipher,origin FROM clawbot_login WHERE owner_id=#{owner} AND attempt=#{attempt} AND expires_at>clock_timestamp()")
    Login login(String owner,UUID attempt);

    @Update("UPDATE clawbot_login SET origin=#{origin} WHERE owner_id=#{owner} AND attempt=#{attempt}")
    void redirect(String owner,UUID attempt,String origin);

    @Delete("DELETE FROM clawbot_login WHERE owner_id=#{owner} AND attempt=#{attempt} AND expires_at>clock_timestamp()")
    int finish(String owner,UUID attempt);

    @Delete("DELETE FROM clawbot_login WHERE expires_at<=clock_timestamp()")
    void expire();

    @Insert("INSERT INTO clawbot_account(connection_id,peer,origin,bot_cipher) VALUES (#{id},#{peer},#{origin},#{cipher})")
    void save(UUID id,String peer,String origin,String cipher);

    @Delete("DELETE FROM clawbot_account WHERE connection_id=#{id}")
    void remove(UUID id);

    @Update("UPDATE clawbot_message SET context_cipher=NULL,media_cipher=NULL WHERE connection_id=#{id}")
    void forget(UUID id);

    @Select("SELECT status FROM clawbot_account WHERE connection_id=#{id}")
    String status(UUID id);

    record Account(String peer,String origin,String cipher,OffsetDateTime since,String cursor) {}
    String FIELDS="peer,origin,bot_cipher,grants_from,cursor_cipher";
    @Select("SELECT "+FIELDS+" FROM clawbot_account WHERE connection_id=#{id}")
    Account account(UUID id);

    @Select(value="""
        UPDATE clawbot_account SET lease=#{lease},lease_until=clock_timestamp()+interval '60 seconds'
        WHERE connection_id=#{id} AND (lease_until IS NULL OR lease_until<clock_timestamp())
        RETURNING """+" "+FIELDS,affectData=true)
    Account acquire(UUID id,UUID lease);

    @Update("""
        UPDATE clawbot_account SET cursor_cipher=coalesce(#{cipher},cursor_cipher),status='LISTENING'
        WHERE connection_id=#{id} AND lease=#{lease} AND lease_until>clock_timestamp()
        """)
    int commitCursor(UUID id,UUID lease,String cipher);

    @Update("""
        UPDATE clawbot_account SET lease=NULL,lease_until=clock_timestamp()+make_interval(secs => #{delay}),status=#{status}
        WHERE connection_id=#{id} AND lease=#{lease}
        """)
    void release(UUID id,UUID lease,String status,int delay);

    record Row(long seq,String id,OffsetDateTime sent,String text,boolean outgoing,String context,String media) {}
    @Insert("""
        INSERT INTO clawbot_message(connection_id,message_id,sent_at,body,outgoing,context_cipher,media_cipher)
        VALUES(#{connection},#{row.id},#{row.sent},#{row.text},#{row.outgoing},#{row.context},#{row.media})
        ON CONFLICT DO NOTHING
        """)
    int add(UUID connection,Row row);

    @Insert("""
        INSERT INTO clawbot_message(connection_id,message_id,sent_at,body,outgoing,client_id,media_cipher)
        VALUES (#{id},#{message},clock_timestamp(),#{text},true,#{client},#{media})
        ON CONFLICT DO NOTHING
        """)
    int sent(UUID id,String client,String message,String text,String media);

    @Select("SELECT message_id FROM clawbot_message WHERE connection_id=#{id} AND client_id=#{client} AND outgoing")
    String receipt(UUID id,String client);

    @Update("""
        UPDATE clawbot_message SET context_cipher=NULL,media_cipher=NULL,body='[消息已撤回]'
        WHERE connection_id=#{id} AND message_id=#{message} AND NOT outgoing
          AND (context_cipher IS NOT NULL OR media_cipher IS NOT NULL OR body<>'[消息已撤回]')
        """)
    int recall(UUID id,String message);

    String MESSAGE="SELECT seq,message_id,sent_at,body,outgoing,context_cipher,media_cipher FROM clawbot_message WHERE connection_id=#{id}";
    @Select(MESSAGE+" AND message_id=#{message}")
    Row message(UUID id,String message);

    @Select(MESSAGE+" AND seq<#{before} ORDER BY seq DESC LIMIT 51")
    List<Row> page(UUID id,long before);

    @Select(MESSAGE+" ORDER BY seq DESC LIMIT 1")
    Row latest(UUID id);

    @Select(MESSAGE+" AND NOT outgoing AND context_cipher IS NOT NULL AND sent_at>#{since} ORDER BY seq DESC LIMIT 1")
    Row recent(UUID id,OffsetDateTime since);

    @Select("SELECT message_id FROM clawbot_message WHERE connection_id=#{id} AND NOT outgoing ORDER BY seq DESC LIMIT 1001")
    List<String> incoming(UUID id);
}
