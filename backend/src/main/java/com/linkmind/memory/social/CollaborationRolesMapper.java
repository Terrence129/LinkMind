package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mapper
interface CollaborationRolesMapper {
    List<Map<String,Object>> actors(@Param("owner") String owner, @Param("event") UUID event);

    int recordBasis(@Param("item") UUID item, @Param("revision") int revision, @Param("source") UUID source,
                    @Param("basis") String basis);

    int recordParticipant(@Param("item") UUID item, @Param("revision") int revision,
                          @Param("position") int position, @Param("role") String role,
                          @Param("mention") String mention, @Param("actor") UUID actor,
                          @Param("mapping") Long mapping);
}
