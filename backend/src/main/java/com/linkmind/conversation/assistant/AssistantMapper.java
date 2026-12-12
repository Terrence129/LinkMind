package com.linkmind.conversation.assistant;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.Optional;

@Mapper
interface AssistantMapper {
    @Select("SELECT revision,display_name,avatar,style,instructions,introduced FROM assistant_preferences WHERE owner_id=#{owner}")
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
            instructions=excluded.instructions,introduced=excluded.introduced
        WHERE assistant_preferences.revision=#{p.revision}
        RETURNING revision,display_name,avatar,style,instructions,introduced
        """, affectData = true)
    Optional<AssistantProfile> save(String owner, AssistantProfile p);
}
