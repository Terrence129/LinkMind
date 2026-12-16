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
    Optional<ClaimedJob> claim(Set<String> owners, UUID claim);

    List<ClaimedJob> claimSiblings(ClaimedJob job);

    @Update("""
        UPDATE memory_job SET usage=coalesce(usage,'[]'::jsonb) || jsonb_build_array(CAST(#{usage} AS jsonb))
        WHERE kind='ORGANIZE' AND item_id=#{job.item} AND item_revision=#{job.revision} AND claim_id=#{job.claim}
        """)
    int appendUsage(ClaimedJob job,String usage);

    Optional<String> sourceStatement(String owner, UUID item, int revision);

    List<Entry> targets(String owner, UUID item, int revision, String related);

    @Select("""
        <script>
        SELECT memory_schedule_reviews(ARRAY[
          <foreach collection="owners" item="owner" separator=",">#{owner}</foreach>
        ]::text[])
        </script>
        """)
    int scheduleReviews(@Param("owners") Set<String> owners);

    record Route(UUID turn,String provider,String model) {}
    record Plan(String provider,String model,int daily,int remaining) {}
    record Coverage(long total,long organized,long reviewed,long pending,long failed) {}

    @Select("""
        SELECT DISTINCT ON (t.provider,t.model) t.id,t.provider,t.model
        FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
        WHERE c.owner_id=#{owner} AND t.entry='CHAT' AND t.state='COMPLETED'
        ORDER BY t.provider,t.model,t.created_at DESC
        """)
    List<Route> routes(String owner);

    @Select("""
        SELECT provider,model,daily_limit,remaining FROM memory_topic_review WHERE owner_id=#{owner}
        """)
    Optional<Plan> plan(String owner);

    @Select("""
        SELECT count(*) AS total,
               count(t.item_id) AS organized,
               count(*) FILTER(WHERE t.entities_reviewed) AS reviewed,
               count(j.id) FILTER(WHERE j.completed_at IS NULL) AS pending,
               count(j.id) FILTER(WHERE j.completed_at IS NOT NULL AND j.last_failure IN ('ORGANIZATION_FAILED','SOURCE_UNAVAILABLE')) AS failed
        FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
        LEFT JOIN memory_topic_member t USING(owner_id,item_id,revision)
        LEFT JOIN memory_job j ON j.owner_id=r.owner_id AND j.kind='ORGANIZE'
          AND j.item_id=r.item_id AND j.item_revision=r.revision
        WHERE r.owner_id=#{owner} AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
        """)
    Coverage coverage(String owner);

    @Insert("""
        INSERT INTO memory_topic_review(owner_id,turn_id,provider,model,daily_limit,remaining)
        SELECT #{owner},t.id,t.provider,t.model,#{daily},#{total}
        FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
        WHERE c.owner_id=#{owner} AND t.id=#{turn} AND t.entry='CHAT' AND t.state='COMPLETED'
        ON CONFLICT(owner_id) DO UPDATE SET turn_id=excluded.turn_id,provider=excluded.provider,
          model=excluded.model,daily_limit=excluded.daily_limit,remaining=excluded.remaining
        """)
    int schedule(String owner,UUID turn,int daily,int total);

    @Update("UPDATE memory_topic_review SET remaining=0 WHERE owner_id=#{owner}")
    void pause(String owner);

    record Unindexed(String owner,UUID item,int revision,String statement) {}

    @Select("""
        <script>
        WITH missing AS MATERIALIZED (
            SELECT i.owner_id,i.id AS item_id,a.revision,r.created_at FROM memory_item i
            JOIN memory_applicability a ON a.item_id=i.id JOIN memory_revision r USING(item_id,revision)
            WHERE i.owner_id IN
              <foreach collection="owners" item="owner" open="(" separator="," close=")">#{owner}</foreach>
              AND NOT i.forgotten AND a.starts&lt;=now() AND (a.ends IS NULL OR a.ends>now()) AND r.state='PUBLISHED'
              AND NOT EXISTS (SELECT FROM memory_embedding e WHERE e.item_id=i.id AND e.revision=a.revision)
        )
        SELECT m.owner_id,m.item_id,m.revision,v.statement FROM missing m JOIN LATERAL (
            SELECT statement FROM memory_supported_revision s
            WHERE s.item_id=m.item_id AND s.revision=m.revision AND s.owner_id=m.owner_id LIMIT 1
        ) v ON true ORDER BY m.created_at,m.item_id LIMIT 8
        </script>
        """)
    List<Unindexed> unindexed(@Param("owners") Set<String> owners);

    @Update("""
        INSERT INTO memory_embedding(owner_id,item_id,revision,e5_small_v1)
        SELECT r.owner_id,r.item_id,r.revision,CAST(#{vector} AS public.vector)
        FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
        WHERE r.owner_id=#{row.owner} AND r.item_id=#{row.item} AND r.revision=#{row.revision}
          AND r.state='PUBLISHED' AND r.statement=#{row.statement}
          AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
        ON CONFLICT DO NOTHING
        """)
    int index(Unindexed row,String vector);

    // Only citations still readable by the owner. Quoted assistant prose is not a tool result.
    record Passage(String speaker,String at,String quote,UUID turn,boolean primarySpeaker,boolean ownerSubject,UUID sourceId,boolean cited) {}

    @Select("""
        WITH citations AS (
            SELECT source_id,source_version,quote,subject_scope,false AS cited FROM memory_evidence
            WHERE item_id=#{item} AND revision=#{revision} AND NOT confirmation
            UNION
            SELECT source_id,source_version,quote,NULL,true FROM memory_context_passage
            WHERE item_id=#{item} AND revision=#{revision} AND cited
        )
        SELECT CASE WHEN c.assistant_speaker THEN 'assistant' WHEN c.owner_speaker THEN 'owner'
                    WHEN c.source_id IS NOT NULL THEN c.source_name
                    WHEN t.entry IN ('MAIN','CHAT') THEN 'owner' ELSE 'document' END AS speaker,
               s.occurred_at::text AS at,left(e.quote,800) AS quote,CASE WHEN t.provider=#{provider} AND t.model=#{model} THEN t.id END AS turn,
               coalesce(e.source_id=b.basis_source_id,false) AS primary_speaker,
               coalesce(e.subject_scope='owner' AND t.id IS NOT NULL AND b.basis_source_id IS NULL,false) AS owner_subject,e.source_id,e.cited
        FROM citations e JOIN memory_reference_source s USING(source_id,source_version)
        JOIN memory_revision b ON b.item_id=#{item} AND b.revision=#{revision}
        LEFT JOIN memory_social_context c ON c.owner_id=s.owner_id AND c.source_id=e.source_id
        LEFT JOIN conversation_turn t ON t.id=s.turn_id AND t.entry IN ('MAIN','CHAT')
        WHERE s.owner_id=#{owner} AND memory_origin_passage_visible(s.owner_id,s.source_id,s.source_version,e.quote)
        ORDER BY primary_speaker DESC,e.cited,owner_subject DESC,s.occurred_at,e.source_id,e.quote LIMIT 8
        """)
    List<Passage> passages(ClaimedJob job);

    // Seed the comparison with the same episode even when pronouns leave no searchable names.
    @Select("""
        WITH origin AS (
            SELECT e.source_id FROM memory_evidence e WHERE e.item_id=#{item} AND e.revision=#{revision}
            UNION
            SELECT p.source_id FROM memory_context_passage p WHERE p.item_id=#{item} AND p.revision=#{revision} AND p.cited
        ), nearby AS (
            SELECT source_id,0 AS distance FROM origin
            UNION ALL
            SELECT b.id,abs(extract(epoch FROM b.occurred_at-a.occurred_at))+1 FROM origin o JOIN memory_social_event a ON a.id=o.source_id
            JOIN memory_social_event b ON b.feed_id=a.feed_id
              AND b.occurred_at BETWEEN a.occurred_at-interval '15 minutes' AND a.occurred_at+interval '15 minutes'
        )
        SELECT t.item_id::text FROM memory_item i JOIN memory_revision t ON i.id=t.item_id AND i.current_revision=t.revision
        JOIN memory_evidence e USING(item_id,revision) JOIN nearby n ON n.source_id=e.source_id
        WHERE i.owner_id=#{owner} AND t.item_id<>#{item} AND NOT e.confirmation GROUP BY t.item_id ORDER BY min(n.distance),1 LIMIT 8
        """)
    List<String> episode(String owner,UUID item,int revision);

    @Select("""
        SELECT s.source_name AS name,true AS speaker,
               NOT s.owner_speaker AND NOT s.assistant_speaker AND s.origin_id IS NULL
               AND e.channel_input->>'observation' IS NULL AS eligible
        FROM memory_revision r JOIN memory_social_context s ON s.source_id=r.basis_source_id
        JOIN memory_social_event e ON e.id=s.source_id
        WHERE s.owner_id=#{owner} AND r.item_id=#{item} AND r.revision=#{revision}
        UNION
        SELECT m.source_name,false,false FROM memory_profile_mention m
        WHERE m.owner_id=#{owner} AND m.item_id=#{item} AND m.revision=#{revision}
        UNION
        SELECT p.mention,false,false FROM memory_social_participant p JOIN memory_social_actor a ON a.id=p.actor_id
        WHERE a.owner_id=#{owner} AND p.item_id=#{item} AND p.revision=#{revision} AND a.mapping_version=p.mapping_version
        ORDER BY 2 DESC,1,3
        """)
    List<Participant> participants(String owner,UUID item,int revision);
    record Participant(String name,boolean speaker,boolean eligible) {}

    record SourceGroup(UUID entityId,UUID conversationId,String label,String title,String kind) {}

    @Select("""
        SELECT entity_id,conversation_id,label,title,kind FROM memory_group_source
        WHERE owner_id=#{owner} AND item_id=#{item} AND revision=#{revision}
        """)
    Optional<SourceGroup> sourceGroup(ClaimedJob job);

    record Anchor(UUID id,String label,String kind,String fact,boolean author,boolean isGroup) {}

    @Select("""
        WITH mentions AS (
            SELECT owner_id,item_id,revision,entity_id,label,kinds[1] AS kind,mention
            FROM memory_entity_ref x WHERE owner_id=#{owner} AND mention NOT IN (-1,-2)
              AND NOT EXISTS (SELECT FROM memory_profile_speaker s WHERE s.owner_id=x.owner_id
                  AND s.subject=x.entity_id AND s.subject=md5('author/'||s.item_id||'/'||s.revision)::uuid)
            UNION ALL
            SELECT s.owner_id,s.item_id,s.revision,s.subject,s.source_name,'person',0
            FROM memory_profile_speaker s
            JOIN memory_revision original ON original.item_id=s.item_id AND original.revision=s.revision
            JOIN memory_social_context known ON known.source_id=original.basis_source_id
            JOIN memory_revision b ON b.item_id=#{item} AND b.revision=#{revision}
            JOIN memory_social_context current ON current.source_id=b.basis_source_id
            WHERE s.owner_id=#{owner} AND s.subject=md5('author/'||s.item_id||'/'||s.revision)::uuid
              AND known.matter_id=current.matter_id AND known.actor_id<>current.actor_id
              AND s.item_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{ids} AS jsonb)))
              AND strpos(#{statement},s.source_name)>0 AND EXISTS (
                  SELECT FROM memory_evidence e WHERE e.item_id=b.item_id AND e.revision=b.revision
                  AND e.source_id=current.source_id AND NOT e.confirmation AND strpos(e.quote,s.source_name)>0
                  AND memory_origin_passage_visible(s.owner_id,e.source_id,e.source_version,e.quote))
              AND NOT EXISTS (SELECT FROM memory_social_presence other WHERE other.owner_id=s.owner_id
                  AND other.matter_id=known.matter_id AND other.source_name=s.source_name AND other.actor_id<>known.actor_id)
        ), candidates AS (
            SELECT DISTINCT ON (x.entity_id) x.entity_id,x.label,x.kind,r.statement,
                   t.organized_at,x.mention=0 AS author
            FROM mentions x JOIN memory_supported_revision r USING(owner_id,item_id,revision)
            JOIN memory_applicability a USING(item_id,revision)
            LEFT JOIN memory_topic_member t USING(owner_id,item_id,revision)
            WHERE x.owner_id=#{owner} AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
              AND x.item_id<>#{item} AND (strpos(lower(#{statement}),lower(x.label))>0
                   OR x.entity_id IN (SELECT entity_id FROM memory_entity_ref
                       WHERE owner_id=#{owner} AND item_id=#{item} AND revision=#{revision})
                   OR x.item_id IN (SELECT value::uuid FROM jsonb_array_elements_text(CAST(#{ids} AS jsonb))))
            -- A more recent account nickname must not hide the description being identified.
            ORDER BY x.entity_id,(strpos(lower(#{statement}),lower(x.label))>0) DESC,
                     (x.mention<>0) DESC,t.organized_at DESC NULLS LAST,x.mention,x.item_id
        )
        SELECT c.entity_id,c.label,c.kind,c.statement,c.author,e.conversation_id IS NOT NULL AS is_group
        FROM candidates c LEFT JOIN memory_entity e ON e.owner_id=#{owner} AND e.entity_id=c.entity_id
        ORDER BY (strpos(lower(#{statement}),lower(label))>0) DESC,organized_at DESC NULLS LAST,c.entity_id LIMIT 16
        """)
    List<Anchor> anchors(String owner, UUID item,int revision,String statement,String ids);

    @Select("""
        SELECT jsonb_build_object('mention',mention,'id',entity_id,'label',label,'kinds',kinds,'role',role,'basis',basis)::text
        FROM memory_entity_ref WHERE owner_id=#{owner} AND item_id=#{item} AND revision=#{revision}
        ORDER BY mention
        """)
    List<String> existing(String owner, UUID item,int revision);

    @Select("SELECT episode_id FROM memory_topic_member WHERE item_id=#{item} AND revision=#{revision}")
    Optional<UUID> episodeId(UUID item,int revision);

    record Member(UUID itemId,int revision,UUID topicId,String statement,String title,UUID episode,String at,String speaker) {}

    @Select("""
        SELECT r.item_id,r.revision,t.topic_id,r.statement,t.topic,t.episode_id,
               coalesce(s.occurred_at,r.valid_from)::text AS at,
               CASE WHEN s.owner_speaker THEN 'owner' WHEN s.assistant_speaker THEN 'assistant' ELSE s.source_name END AS speaker
        FROM memory_supported_revision r LEFT JOIN memory_topic_member t USING(owner_id,item_id,revision)
        JOIN memory_applicability a USING(item_id,revision)
        JOIN memory_revision b USING(item_id,revision)
        LEFT JOIN memory_social_context s ON s.source_id=b.basis_source_id AND s.owner_id=r.owner_id
        JOIN jsonb_array_elements_text(CAST(#{related} AS jsonb)) WITH ORDINALITY hits(id,pos)
          ON r.item_id=hits.id::uuid
        WHERE r.owner_id=#{owner} AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now())
        ORDER BY hits.pos LIMIT 12
        """)
    List<Member> topics(String owner,String related);

    @Select("""
        SELECT topic_id FROM memory_topic_member WHERE owner_id=#{owner} AND item_id=#{item}
          AND revision<=#{revision} ORDER BY revision DESC LIMIT 1
        """)
    Optional<UUID> previous(String owner,UUID item,int revision);

    @Insert("""
        INSERT INTO memory_topic_member(owner_id,item_id,revision,topic,cues,prominence,topic_id,experience,related,entities_reviewed,episode_id,speaker_entity_id)
        VALUES(#{owner},#{item},#{revision},#{topic},#{cues},#{prominence},#{id},nullif(#{experience},''),CAST(#{related} AS jsonb),true,#{episode},#{speakerEntity})
        ON CONFLICT (item_id,revision) DO UPDATE SET topic=excluded.topic,cues=excluded.cues,
            prominence=excluded.prominence,organized_at=now(),topic_id=excluded.topic_id,
            experience=excluded.experience,related=excluded.related,
            entities_reviewed=true,episode_id=excluded.episode_id,speaker_entity_id=excluded.speaker_entity_id
        """)
    void organize(String owner, UUID item, int revision, String topic, String cues, int prominence, UUID id,
                  String experience,String related,UUID episode,UUID speakerEntity);

    @org.apache.ibatis.annotations.Delete("DELETE FROM memory_entity_ref WHERE owner_id=#{owner} AND item_id=#{item} AND revision=#{revision}")
    void clearMentions(String owner, UUID item, int revision);

    @Insert("""
        WITH refs AS MATERIALIZED (
            SELECT * FROM jsonb_to_recordset(CAST(#{entities} AS jsonb))
                x(mention integer,id uuid,label text,kinds text[],role text,basis text)
            WHERE EXISTS (SELECT FROM memory_item i JOIN memory_revision r ON r.item_id=i.id
                WHERE i.owner_id=#{owner} AND i.id=#{item} AND r.revision=#{revision})
        ), created AS (
            INSERT INTO memory_entity(owner_id,entity_id,conversation_id)
            SELECT DISTINCT #{owner},id,CASE WHEN id=#{group.entityId,jdbcType=OTHER}
                THEN CAST(#{group.conversationId,jdbcType=OTHER} AS uuid) END
            FROM refs ON CONFLICT(owner_id,entity_id) DO NOTHING
        )
        INSERT INTO memory_entity_ref(owner_id,item_id,revision,mention,entity_id,label,kinds,role,basis)
        SELECT #{owner},#{item},#{revision},mention,id,label,kinds,role,basis FROM refs
        """)
    int insertMentions(String owner, UUID item, int revision,String entities,SourceGroup group);

    @Update("""
        UPDATE memory_topic_member t SET topic_id=#{id}
        WHERE owner_id=#{owner} AND item_id=#{member.itemId} AND revision=#{member.revision}
          AND topic_id=#{member.topicId} AND EXISTS (
            SELECT FROM memory_supported_revision r JOIN memory_applicability a USING(item_id,revision)
            WHERE r.item_id=t.item_id AND r.revision=t.revision AND r.owner_id=t.owner_id
            AND r.state='PUBLISHED' AND a.starts<=now() AND (a.ends IS NULL OR a.ends>now()))
        """)
    int move(String owner, Member member, UUID id);

    Integer lockClaim(UUID item, int revision, UUID claim);

    int copyEvidence(String owner, UUID item, int revision, UUID target);

    boolean missingEvidence(UUID item, int revision, UUID target);

    Integer readableTarget(String owner, UUID target);

    int redirectRevision(UUID item, int revision, UUID target);

    int removeApplicability(UUID item, int revision);

    int retireItem(String owner, UUID item);

    int bumpOwnerVersion(@Param("owner") String owner);

    int finish(UUID item, int revision, UUID claim, String reason, UUID root);

    @Select("""
        SELECT EXISTS (SELECT FROM memory_topic_member t JOIN memory_supported_revision r USING(owner_id,item_id,revision)
          WHERE t.owner_id=#{owner} AND t.item_id=#{item} AND t.revision=#{revision} AND t.topic_id=#{topic}
            AND t.topic=#{title} AND t.cues=#{cues} AND t.prominence=#{prominence}
            AND coalesce(t.experience,'')=#{experience} AND t.related=CAST(#{related} AS jsonb)
            AND t.entities_reviewed AND t.episode_id=#{episode}
            AND t.speaker_entity_id IS NOT DISTINCT FROM #{speakerEntity,jdbcType=OTHER}
            AND coalesce((SELECT jsonb_agg(jsonb_build_object('mention',x.mention,'id',x.entity_id,'label',x.label,
                   'kinds',x.kinds,'role',x.role,'basis',x.basis) ORDER BY x.mention)
                FROM memory_entity_ref x JOIN memory_entity e USING(owner_id,entity_id)
                WHERE x.owner_id=t.owner_id AND x.item_id=t.item_id AND x.revision=t.revision),
                '[]'::jsonb)=CAST(#{entities} AS jsonb)
            AND r.state='PUBLISHED')
        """)
    boolean indexed(String owner,UUID item,int revision,UUID topic,String title,String cues,
                    int prominence,String experience,String related,String entities,UUID episode,UUID speakerEntity);

    @Update("""
        <script>
        UPDATE memory_job j SET completed_at=now(),claim_id=NULL,last_failure='ANALYSIS_STOPPED'
        FROM memory_job d WHERE d.kind='ANALYZE' AND d.stopped_at IS NOT NULL
          AND d.owner_id=j.owner_id AND d.turn_id=j.turn_id AND j.kind='ORGANIZE'
          AND j.completed_at IS NULL AND j.owner_id IN
          <foreach collection="owners" item="owner" open="(" separator="," close=")">#{owner}</foreach>
        </script>
        """)
    int settleStopped(Set<String> owners);

    int retry(UUID item, int revision, UUID claim, String reason);

    record ClaimedJob(UUID item, int revision, String owner, UUID claim, String provider, String model,
                      String configuration, boolean topicOnly, boolean observed, boolean retrying) {}
    record Entry(UUID itemId, String statement) {}
}
