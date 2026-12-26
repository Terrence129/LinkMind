package com.linkmind.channel.im;

import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.List;

@Mapper
interface ImMessageMapper {
    record Row(String id, String roomId, long seq, String owner, String senderKind, String sender,
               String clientId, String kind, String body, String replyId, boolean favorite,
               Instant createdAt, Instant recalledAt, String requestHash) {}

    // Every projection, including previews, replies, requests by ID and favorites, uses this join.
    String VISIBLE = """
        SELECT x.id::text,x.room_id::text,x.seq,x.owner::text,x.sender_kind,
          (p.card->lower(x.sender_kind))::text AS sender,
          CASE WHEN x.owner=m.owner THEN x.client_id ELSE '' END AS client_id,x.kind,x.body::text,x.reply_id::text,
          f.message_id IS NOT NULL AS favorite,x.created_at,x.recalled_at,x.request_hash
        FROM im_message x
        JOIN im_member m ON m.owner=#{owner}::uuid AND m.room_id=x.room_id AND x.seq>=m.first_seq
        JOIN im_person p ON p.owner=x.owner
        LEFT JOIN im_favorite f ON f.owner=m.owner AND f.message_id=x.id
        """;
    String CONTAINS = """
         AND (#{q}='' OR (x.recalled_at IS NULL AND strpos(x.search_text,lower(#{q}))>0))
        """;

    @Select(VISIBLE + """
        WHERE x.room_id=#{room}::uuid AND (#{before}::bigint IS NULL OR x.seq<#{before})
        """ + CONTAINS + " ORDER BY x.seq DESC LIMIT #{limit}")
    List<Row> older(String owner, String room, Long before, String q, int limit);

    @Select(VISIBLE + """
        WHERE x.room_id=#{room}::uuid AND x.seq>#{after}
        """ + CONTAINS + " ORDER BY x.seq LIMIT #{limit}")
    List<Row> newer(String owner, String room, long after, String q, int limit);

    @Select(VISIBLE + """
        WHERE x.recalled_at IS NULL AND (#{before}::uuid IS NULL OR (x.created_at,x.id)<
          (SELECT b.created_at,b.id FROM im_message b JOIN im_member a ON b.room_id=a.room_id AND b.seq>=a.first_seq
            WHERE b.id=#{before}::uuid AND a.owner=#{owner}::uuid))
        """ + CONTAINS + " ORDER BY x.created_at DESC,x.id DESC LIMIT #{limit}")
    List<Row> search(String owner, String before, String q, int limit);

    @Select(VISIBLE + """
        WHERE f.message_id IS NOT NULL AND x.recalled_at IS NULL
          AND (#{before}::uuid IS NULL OR (f.saved_at,x.id)<
             (SELECT b.saved_at,b.message_id FROM im_favorite b WHERE b.owner=#{owner}::uuid AND b.message_id=#{before}::uuid))
        """ + CONTAINS + " ORDER BY f.saved_at DESC,x.id DESC LIMIT #{limit}")
    List<Row> favorites(String owner, String before, String q, int limit);

    @Select(VISIBLE + " WHERE x.id=ANY(string_to_array(#{ids},',')::uuid[])")
    List<Row> byIds(String owner, String ids);

    @Select(VISIBLE + """
        JOIN im_room r ON r.id=m.room_id AND r.latest_seq=x.seq
        WHERE (#{room}::uuid IS NULL OR r.id=#{room}::uuid)
        """)
    List<Row> latest(String owner, String room);

    @Select(VISIBLE + """
        WHERE x.room_id=#{room}::uuid AND x.owner=m.owner AND x.sender_kind=#{senderKind}
          AND x.client_id=#{client} ORDER BY x.batch_index
        """)
    List<Row> sent(String owner, String room, String senderKind, String client);

    @Select("""
        SELECT x.room_id::text FROM im_message x JOIN im_member m ON x.room_id=m.room_id AND x.seq>=m.first_seq
        WHERE x.id=#{id}::uuid AND m.owner=#{owner}::uuid
        """)
    String room(String owner, String id);

    @Select(value="""
        WITH head AS (
            UPDATE im_room SET latest_seq=latest_seq+1,updated_at=clock_timestamp()
            WHERE id=#{room}::uuid RETURNING latest_seq,updated_at
        )
        INSERT INTO im_message(room_id,seq,owner,sender_kind,client_id,batch_index,request_hash,kind,body,search_text,reply_id,created_at)
        SELECT #{room}::uuid,latest_seq,#{owner}::uuid,#{senderKind},#{client},#{index},#{hash},#{kind},
            #{body}::jsonb,lower(#{search}),#{reply}::uuid,updated_at FROM head
        ON CONFLICT(room_id,owner,sender_kind,client_id,batch_index) DO NOTHING
        RETURNING id::text
        """, affectData=true)
    String append(String owner, String room, String senderKind, String client, int index, String hash,
                  String kind, String body, String search, String reply);

    @Insert("""
        INSERT INTO im_message_media(message_id,attachment_id)
        SELECT #{id}::uuid,unnest(string_to_array(#{attachments},',')::uuid[])
        """)
    void attachments(String id, String attachments);

    @Update("""
        UPDATE im_message x SET recalled_at=clock_timestamp(),body='{}'::jsonb,search_text='',reply_id=NULL
        WHERE id=#{id}::uuid AND owner=#{owner}::uuid AND sender_kind='HUMAN' AND kind<>'SYSTEM'
          AND recalled_at IS NULL AND created_at>=clock_timestamp()-interval '2 minutes'
          AND EXISTS(SELECT FROM im_member m WHERE m.room_id=x.room_id AND m.owner=x.owner AND x.seq>=m.first_seq)
        """)
    int recall(String owner, String id);

    @Insert("""
        INSERT INTO im_favorite(owner,message_id)
        SELECT m.owner,x.id FROM im_message x JOIN im_member m ON x.room_id=m.room_id AND x.seq>=m.first_seq
        WHERE m.owner=#{owner}::uuid AND x.id=#{id}::uuid AND x.recalled_at IS NULL AND x.kind<>'SYSTEM'
        ON CONFLICT(owner,message_id) DO UPDATE SET saved_at=im_favorite.saved_at
        """)
    int save(String owner, String id);

    @Delete("DELETE FROM im_favorite WHERE owner=#{owner}::uuid AND message_id=#{id}::uuid")
    void unsave(String owner, String id);
}
