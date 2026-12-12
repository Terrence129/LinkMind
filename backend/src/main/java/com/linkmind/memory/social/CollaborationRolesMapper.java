package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Mapper
interface CollaborationRolesMapper {
    List<Map<String,Object>> actors(String owner, UUID event);

    int recordBasis(UUID item, int revision, UUID source, String basis);

    int recordParticipant(UUID item, int revision, int position, String role, String mention, UUID actor,
                          Long mapping);
}
