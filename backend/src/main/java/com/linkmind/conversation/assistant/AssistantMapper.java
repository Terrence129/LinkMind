package com.linkmind.conversation.assistant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.Optional;

@Mapper
interface AssistantMapper {
    @Select("SELECT revision,display_name,avatar,style,instructions,introduced,deleted FROM assistant_preferences WHERE owner_id=#{owner}")
    Optional<AssistantProfile> profile(String owner);

    @Select("SELECT display_name AS assistant_name,style,instructions FROM assistant_preferences WHERE owner_id=#{owner}")
    Optional<AssistantContext.Preferences> preferences(String owner);

    // A stale first save must fail even if two clients observed the initial empty profile.
    @Select(value = """
        INSERT INTO assistant_preferences(owner_id,revision,display_name,avatar,style,instructions,introduced)
        SELECT #{owner},1,#{p.displayName},#{p.avatar},#{p.style},#{p.instructions},#{p.introduced}
        WHERE #{p.revision}=0 OR EXISTS (SELECT FROM assistant_preferences WHERE owner_id=#{owner} AND revision=#{p.revision})
        ON CONFLICT (owner_id) DO UPDATE SET revision=assistant_preferences.revision+1,
            display_name=excluded.display_name,avatar=excluded.avatar,style=excluded.style,
            instructions=excluded.instructions,introduced=excluded.introduced,deleted=false
        WHERE assistant_preferences.revision=#{p.revision}
        RETURNING revision,display_name,avatar,style,instructions,introduced,deleted
        """, affectData = true)
    Optional<AssistantProfile> save(String owner, AssistantProfile p);

    @Select("SELECT id FROM conversation WHERE owner_id=#{owner} AND deleted_at IS NULL AND entry='MAIN' FOR UPDATE")
    Optional<java.util.UUID> lockMain(String owner);

    @Select("""
        SELECT EXISTS(SELECT FROM conversation_turn WHERE conversation_id=#{id} AND state IN ('RUNNING','QUEUED'))
            OR EXISTS(SELECT FROM delegated_work WHERE main_id=#{id} AND state IN ('ACTIVE','WAITING'))
        """)
    boolean busy(java.util.UUID id);

    @org.apache.ibatis.annotations.Update("UPDATE conversation SET deleted_at=now(),fixture_tools_version=fixture_tools_version+1 WHERE id=#{id}")
    void retire(java.util.UUID id);

    @org.apache.ibatis.annotations.Update("UPDATE assistant_preferences SET deleted=true WHERE owner_id=#{owner}")
    void markDeleted(String owner);

    @Select(value="SELECT true FROM memory_clear_shared(#{owner})", affectData=true)
    boolean clearMemory(String owner);
}
