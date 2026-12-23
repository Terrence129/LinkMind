package com.linkmind.conversation.assistant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.Optional;

@Mapper
interface AssistantMapper {
    @Select("SELECT revision,display_name,avatar,style,instructions,introduced,deleted,paused,generation FROM assistant_preferences WHERE owner_id=#{owner}")
    Optional<AssistantProfile> profile(String owner);

    @Select("SELECT display_name AS assistant_name,style,instructions FROM assistant_preferences WHERE owner_id=#{owner} AND NOT paused AND NOT deleted")
    Optional<AssistantContext.Preferences> preferences(String owner);

    // A stale first save must fail even if two clients observed the initial empty profile.
    @Select(value = """
        INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced)
        SELECT #{owner},1,#{p.displayName},#{p.avatar},#{p.style},#{p.instructions},#{p.introduced}
        WHERE #{p.revision}=0 OR EXISTS (SELECT FROM assistant_preferences WHERE owner_id=#{owner} AND revision=#{p.revision})
        ON CONFLICT (owner_id) DO UPDATE SET revision=assistant_preferences.revision+1,
            display_name=excluded.display_name,avatar=excluded.avatar,style=excluded.style,
            instructions=excluded.instructions,introduced=excluded.introduced
        WHERE assistant_preferences.revision=#{p.revision} AND NOT assistant_preferences.deleted
        RETURNING revision,display_name,avatar,style,instructions,introduced,deleted,paused,generation
        """, affectData = true)
    Optional<AssistantProfile> save(String owner, AssistantProfile p);

    @Select("""
        SELECT EXISTS(SELECT FROM conversation_turn WHERE conversation_id=#{id} AND state IN ('RUNNING','QUEUED'))
            OR EXISTS(SELECT FROM delegated_work WHERE main_id=#{id} AND state IN ('ACTIVE','WAITING'))
        """)
    boolean busy(java.util.UUID id);

    @org.apache.ibatis.annotations.Update("UPDATE conversation SET deleted_at=now(),fixture_tools_version=fixture_tools_version+1 WHERE id=#{id}")
    void retire(java.util.UUID id);

    @Select(value = """
        INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced,
            deleted,paused,generation,generation_started_at)
        SELECT #{owner},1,'','','','',#{action}='reset',#{action}='delete',#{action}='pause',2,clock_timestamp()
        WHERE (#{revision}=0 AND #{action} IN ('pause','reset','delete'))
           OR EXISTS(SELECT FROM assistant_preferences WHERE owner_id=#{owner} AND revision=#{revision})
        ON CONFLICT (owner_id) DO UPDATE SET revision=assistant_preferences.revision+1,
            generation=assistant_preferences.generation+1,generation_started_at=clock_timestamp(),
            deleted=excluded.deleted,paused=excluded.paused,
            display_name=CASE WHEN #{clear} THEN '' ELSE assistant_preferences.display_name END,
            avatar=CASE WHEN #{clear} THEN '' ELSE assistant_preferences.avatar END,
            style=CASE WHEN #{clear} THEN '' ELSE assistant_preferences.style END,
            instructions=CASE WHEN #{clear} THEN '' ELSE assistant_preferences.instructions END,
            introduced=CASE WHEN #{clear} THEN excluded.introduced ELSE assistant_preferences.introduced END
        WHERE assistant_preferences.revision=#{revision}
          AND CASE WHEN assistant_preferences.deleted THEN #{action}='recreate'
                   WHEN assistant_preferences.paused THEN #{action} IN ('resume','reset','delete')
                   ELSE #{action} IN ('pause','reset','delete') END
        RETURNING revision,display_name,avatar,style,instructions,introduced,deleted,paused,generation
        """, affectData=true)
    Optional<AssistantProfile> change(String owner,long revision,String action,boolean clear);

    @Select("""
        SELECT c.id FROM conversation c WHERE c.owner_id=#{owner} AND c.entry IN ('WORKER','EXTERNAL')
          AND EXISTS(SELECT FROM conversation_turn t WHERE t.conversation_id=c.id AND t.state IN ('RUNNING','QUEUED'))
        ORDER BY c.id FOR UPDATE
        """)
    java.util.List<java.util.UUID> executing(String owner);

    @org.apache.ibatis.annotations.Update("""
        UPDATE connector_operation o SET state=CASE WHEN o.state='PENDING' THEN 'EXPIRED' ELSE 'STOPPED' END,
            detail='助手状态已更改',changed_at=now(),resume=false,result=NULL
        FROM conversation c WHERE c.id=o.conversation_id AND c.owner_id=#{owner}
          AND c.entry<>'CHAT' AND o.state IN ('PENDING','ACTIVE','RETRYING')
        """)
    void stopPending(String owner);

    @Select(value="SELECT true FROM memory_clear_shared(#{owner})", affectData=true)
    boolean clearMemory(String owner);
}
