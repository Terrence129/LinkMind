package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mapper
interface CollaborationRolesMapper {
    List<Map<String,Object>> actors(String owner, UUID event);

    @org.apache.ibatis.annotations.Insert("""
        INSERT INTO memory_identity_evidence(owner_id,source_id,source_version,actor,other_key,same_person)
        SELECT s.owner_id,s.source_id,s.source_version,s.actor_id,#{key},true
        FROM memory_social_context s
        WHERE s.owner_id=#{owner} AND s.source_id=#{source} AND s.origin_id IS NULL
          AND NOT s.owner_speaker AND NOT s.assistant_speaker AND strpos(s.body,#{quote})>0
          AND EXISTS(SELECT FROM memory_social_presence p WHERE p.source_id=s.source_id AND NOT p.mentioned)
        ON CONFLICT DO NOTHING
        """)
    int claim(String owner,UUID source,String quote,String key);

    @org.apache.ibatis.annotations.Insert("""
        WITH people AS MATERIALIZED (
            SELECT DISTINCT p.actor_id,p.application,p.source_name,a.speaker_key
            FROM memory_social_presence p JOIN memory_social_actor a ON a.id=p.actor_id
            WHERE p.owner_id=#{owner} AND NOT p.owner_speaker AND NOT p.assistant_speaker
              AND (p.source_name IN (#{first},#{second}) OR a.speaker_key IN (#{first},#{second}))
        ), one AS (
            SELECT DISTINCT actor_id,application FROM people WHERE #{first} IN (source_name,speaker_key)
        ), two AS (
            SELECT DISTINCT actor_id,application FROM people WHERE #{second} IN (source_name,speaker_key)
        )
        INSERT INTO memory_identity_evidence(owner_id,source_id,source_version,actor,peer,same_person)
        SELECT s.owner_id,s.source_id,s.source_version,a.actor_id,b.actor_id,#{same}
        FROM memory_user_source s CROSS JOIN one a CROSS JOIN two b
        WHERE s.owner_id=#{owner} AND s.source_id=#{source} AND s.turn_id=#{turn} AND strpos(s.original,#{quote})>0
          AND NOT EXISTS(SELECT FROM channel_owner_origin o WHERE o.turn_id=s.turn_id)
          AND NOT EXISTS(SELECT FROM channel_event e WHERE e.private_turn_id=s.turn_id)
          AND a.application<>b.application AND (SELECT count(*) FROM one)=1 AND (SELECT count(*) FROM two)=1
          AND NOT EXISTS(SELECT FROM memory_source_exclusion x WHERE x.owner_id=s.owner_id AND x.source_id=s.source_id)
        ON CONFLICT DO NOTHING
        """)
    int introduction(String owner,UUID source,UUID turn,String quote,String first,String second,boolean same);

    boolean mentioned(UUID event,UUID actor,String name);

    int recordBasis(UUID item, int revision, UUID source, String basis);

    int recordParticipant(UUID item, int revision, int position, String role, String mention, UUID actor,
                          Long mapping);
}
