package com.linkmind.channel;

import org.apache.ibatis.annotations.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface ExplorationMapper {
    record Preference(long revision,String mode,Boolean independent,int dailyLimit,BigDecimal dailyUsd,boolean learnSnapshots) {}
    record Usage(int attempts,BigDecimal used,int saved,OffsetDateTime lastAt,String status) {}
    record Target(UUID resource,UUID connection,long version,String application,String thread,String title,
                  UUID source,String fragment,boolean interaction,String previous,UUID profile,String profileBody) {}

    String SETTINGS="SELECT revision,mode,independent,daily_limit,daily_usd,learn_snapshots FROM social_exploration s WHERE owner_id=#{owner}";
    @Select(SETTINGS)
    Optional<Preference> preference(String owner);

    @Select(SETTINGS+" FOR UPDATE")
    Optional<Preference> lock(String owner);

    @Insert("""
        INSERT INTO social_exploration(owner_id,mode,independent,daily_limit,daily_usd,learn_snapshots)
        SELECT #{owner},#{p.mode},#{p.independent},#{p.dailyLimit},#{p.dailyUsd},#{p.learnSnapshots}
        WHERE #{p.revision}=0 OR EXISTS(SELECT FROM social_exploration WHERE owner_id=#{owner})
        ON CONFLICT(owner_id) DO UPDATE SET mode=excluded.mode,independent=excluded.independent,
          daily_limit=excluded.daily_limit,daily_usd=excluded.daily_usd,learn_snapshots=excluded.learn_snapshots,revision=social_exploration.revision+1,
          changed_at=clock_timestamp(),next_at=clock_timestamp(),last_status=NULL
        WHERE social_exploration.revision=#{p.revision}
        """)
    int save(String owner,Preference p);

    @Select("""
        SELECT count(*)::int AS attempts,coalesce(sum(cost),0) AS used,coalesce(sum(source_count),0)::int AS saved,max(started_at) AS last_at,
          (SELECT last_status FROM social_exploration WHERE owner_id=#{owner})
        FROM social_visit WHERE owner_id=#{owner} AND started_at>=date_trunc('day',clock_timestamp(),'UTC')
        """)
    Usage usage(String owner);

    String FREE="""
        AND s.mode<>'ASK' AND s.next_at<=clock_timestamp()
        AND NOT EXISTS(SELECT FROM conversation_turn t JOIN conversation c ON c.id=t.conversation_id
          WHERE c.owner_id=s.owner_id AND t.state IN ('RUNNING','QUEUED'))
        """;
    @Select("SELECT owner_id FROM social_exploration s WHERE true "+FREE+" ORDER BY s.next_at LIMIT 1")
    Optional<String> due();

    @Select(SETTINGS+" "+FREE+" FOR UPDATE SKIP LOCKED")
    Optional<Preference> claim(String owner);

    @Update("""
        UPDATE social_exploration SET last_status=#{state},next_at=clock_timestamp()+#{seconds}*interval '1 second'
        WHERE owner_id=#{owner} AND revision=#{revision}
        """)
    void defer(String owner,long revision,String state,int seconds);

    // Only the current, unpaired, doubly opted-in contact can be considered.
    @Select("""
        SELECT h.conversation_id,h.connection_id,h.version,h.application,h.thread_id,r.title,
               cue.source_id,cue.quote,coalesce(cue.occurred_at>greatest(s.changed_at,v.last_at),false),v.previous,profile.id,profile.body
        FROM social_exploration s JOIN channel_memory_scope h ON h.owner_id=s.owner_id
        JOIN channel_resource r ON r.conversation_id=h.conversation_id
        LEFT JOIN LATERAL (
          SELECT started_at AS last_at,state AS previous FROM social_visit
          WHERE resource=h.conversation_id AND owner_id=s.owner_id ORDER BY started_at DESC LIMIT 1
        ) v ON true
        LEFT JOIN LATERAL (
          SELECT e.id AS source_id,e.occurred_at,left(x.quote,400) AS quote
          FROM memory_social_feed f JOIN memory_social_event e ON f.id=e.feed_id
          JOIN memory_search_fragment x ON x.owner_id=f.owner_id AND x.source_id=e.id
          WHERE f.matter_id=h.conversation_id AND f.owner_id=h.owner_id
            AND e.channel_input->>'ordinary'='true' AND e.channel_input->>'assistant'='false'
            AND e.channel_input->>'observation' IS NULL
          ORDER BY e.occurred_at DESC,e.id,x.ordinal LIMIT 1
        ) cue ON true
        LEFT JOIN LATERAL (
          SELECT e.id,e.body FROM memory_social_feed f JOIN memory_social_event e ON f.id=e.feed_id
          WHERE f.matter_id=h.conversation_id AND f.owner_id=h.owner_id AND f.active
            AND e.channel_input->>'observation'='PROFILE'
          ORDER BY e.occurred_at DESC LIMIT 1
        ) profile ON EXISTS (SELECT FROM memory_reference_source x WHERE x.owner_id=s.owner_id AND x.source_id=profile.id)
          AND NOT EXISTS (SELECT FROM memory_source_exclusion x WHERE x.owner_id=s.owner_id AND x.source_id=profile.id)
        WHERE s.owner_id=#{owner} AND r.explore AND r.kind='direct' AND h.observed_since IS NOT NULL
          AND h.application IN ('wechat','douyin')
          AND (cue.occurred_at>greatest(s.changed_at,v.last_at)
            OR (s.mode='IDLE' AND (v.last_at IS NULL OR v.last_at<now()-interval '6 hours')))
        ORDER BY coalesce(cue.occurred_at>greatest(s.changed_at,v.last_at),false) DESC,
            v.last_at NULLS FIRST,h.conversation_id LIMIT 1
        """)
    Optional<Target> target(String owner);

    @Insert("""
        INSERT INTO social_visit(id,owner_id,resource,revision,version,cost,state)
        VALUES (#{id},#{owner},#{t.resource},#{p.revision},#{t.version},#{cost},'RESERVED')
        """)
    void reserve(UUID id,String owner,Target t,Preference p,BigDecimal cost);

    @Select("""
        SELECT EXISTS (SELECT FROM social_visit v JOIN social_exploration s USING(owner_id,revision)
          JOIN channel_memory_scope h ON h.conversation_id=v.resource AND h.owner_id=s.owner_id AND h.version=v.version
          JOIN channel_resource r ON r.conversation_id=h.conversation_id
          WHERE v.id=#{id} AND v.state='RESERVED' AND r.explore AND r.kind='direct'
            AND h.observed_since IS NOT NULL AND h.connection_id=#{t.connection} AND s.mode<>'ASK'
            AND v.started_at>clock_timestamp()-interval '2 minutes'
            AND (CAST(#{t.profile} AS uuid) IS NULL OR (
                EXISTS(SELECT FROM memory_reference_source x WHERE x.owner_id=s.owner_id AND x.source_id=#{t.profile})
                AND NOT EXISTS(SELECT FROM memory_source_exclusion x WHERE x.owner_id=s.owner_id AND x.source_id=#{t.profile})))
            AND (CAST(#{t.source} AS uuid) IS NULL OR EXISTS(SELECT FROM memory_search_fragment x
                WHERE x.owner_id=s.owner_id AND x.source_id=#{t.source} AND left(x.quote,400)=#{t.fragment})))
        """)
    boolean current(UUID id,Target t);

    @Update("""
        UPDATE social_visit SET cost=coalesce(#{cost},cost),state=#{state},source_count=#{count}
        WHERE id=#{id} AND state='RESERVED'
        """)
    int finish(UUID id,BigDecimal cost,String state,int count);
}
