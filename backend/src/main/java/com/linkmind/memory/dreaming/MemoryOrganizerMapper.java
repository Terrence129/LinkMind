package com.linkmind.memory.dreaming;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
interface MemoryOrganizerMapper {
    Optional<ClaimedJob> claim(@Param("owners") Set<String> owners, @Param("claim") UUID claim);

    Optional<String> sourceStatement(@Param("owner") String owner, @Param("item") UUID item,
                                     @Param("revision") int revision);

    List<Entry> targets(@Param("owner") String owner, @Param("item") UUID item, @Param("revision") int revision,
                        @Param("related") String related);

    record Unindexed(String owner,UUID item,int revision,String statement) {}

    @Select("""
        <script>
        SELECT t.owner_id,t.item_id,t.revision,r.statement
        FROM memory_topic_member t JOIN memory_supported_revision r USING(owner_id,item_id,revision)
        JOIN memory_applicability a USING(item_id,revision)
        WHERE t.owner_id IN
          <foreach collection="owners" item="owner" open="(" separator="," close=")">#{owner}</foreach>
          AND t.e5_small_v1 IS NULL AND r.state='PUBLISHED' AND a.starts&lt;=now() AND (a.ends IS NULL OR a.ends>now())
        ORDER BY t.organized_at,t.item_id LIMIT 8
        </script>
        """)
    List<Unindexed> unindexed(@Param("owners") Set<String> owners);

    @Update("""
        UPDATE memory_topic_member t
        SET e5_small_v1=ARRAY(SELECT value::real FROM jsonb_array_elements_text(CAST(#{vector} AS jsonb)))
        WHERE owner_id=#{row.owner} AND item_id=#{row.item} AND revision=#{row.revision}
          AND e5_small_v1 IS NULL AND EXISTS (
              SELECT FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
              WHERE r.owner_id=t.owner_id AND r.item_id=t.item_id AND r.revision=t.revision
                AND r.state='PUBLISHED' AND r.statement=#{row.statement}
                AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now()))
        """)
    int index(Unindexed row,String vector);

    record Member(UUID itemId,int revision,UUID topicId,String statement,String title) {}

    @Select("""
        SELECT t.item_id,t.revision,t.topic_id,r.statement,t.topic
        FROM memory_topic_member t JOIN memory_supported_revision r USING(owner_id,item_id,revision)
        JOIN memory_applicability a USING(item_id,revision)
        JOIN jsonb_array_elements_text(CAST(#{related} AS jsonb)) WITH ORDINALITY hits(id,pos)
          ON t.item_id=hits.id::uuid
        WHERE t.owner_id=#{owner} AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
        ORDER BY hits.pos LIMIT 12
        """)
    List<Member> topics(String owner,String related);

    @Select("""
        SELECT topic_id FROM memory_topic_member WHERE owner_id=#{owner} AND item_id=#{item}
          AND revision<=#{revision} ORDER BY revision DESC LIMIT 1
        """)
    Optional<UUID> previous(String owner,UUID item,int revision);

    @Insert("""
        INSERT INTO memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,topic_id,e5_small_v1)
        VALUES(#{owner},#{item},#{revision},#{topic},#{cues},#{prominence},#{id},
              CASE WHEN CAST(#{vector} AS text) IS NOT NULL THEN
                  ARRAY(SELECT value::real FROM jsonb_array_elements_text(CAST(#{vector} AS jsonb))) END)
        ON CONFLICT (item_id,revision) DO UPDATE SET topic=excluded.topic,cues=excluded.cues,
            prominence=excluded.prominence,organized_at=now(),topic_id=excluded.topic_id,
            e5_small_v1=coalesce(excluded.e5_small_v1,memory_topic_member.e5_small_v1)
        """)
    void organize(String owner, UUID item, int revision, String topic, String cues, int prominence, UUID id, String vector);

    @Update("""
        UPDATE memory_topic_member t SET topic_id=#{id},organized_at=now()
        WHERE owner_id=#{owner} AND item_id=#{member.itemId} AND revision=#{member.revision}
          AND topic_id=#{member.topicId} AND EXISTS (
            SELECT FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
            WHERE r.item_id=t.item_id AND r.revision=t.revision AND r.owner_id=t.owner_id
            AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now()))
        """)
    int move(String owner, Member member, UUID id);

    Integer lockClaim(@Param("item") UUID item, @Param("revision") int revision, @Param("claim") UUID claim);

    int copyEvidence(@Param("owner") String owner, @Param("item") UUID item, @Param("revision") int revision,
                     @Param("target") UUID target);

    Integer readableTarget(@Param("owner") String owner, @Param("target") UUID target);

    int redirectRevision(@Param("item") UUID item, @Param("revision") int revision, @Param("target") UUID target);

    int removeApplicability(@Param("item") UUID item, @Param("revision") int revision);

    int retireItem(@Param("owner") String owner, @Param("item") UUID item);

    int bumpOwnerVersion(@Param("owner") String owner);

    int finish(@Param("item") UUID item, @Param("revision") int revision, @Param("claim") UUID claim);

    int retry(@Param("item") UUID item, @Param("revision") int revision, @Param("claim") UUID claim,
              @Param("reason") String reason);

    record ClaimedJob(UUID item, int revision, String owner, UUID claim, String provider, String model,
                      String configuration, boolean topicOnly) {}
    record Entry(UUID itemId, String statement) {}
}
