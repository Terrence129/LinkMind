package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface CollaborationSourcesMapper {
    boolean hasMatter(String owner, UUID matter, String label);

    Optional<UUID> insertFeed(UUID id, String owner, String app, String account, String channel, UUID matter,
                              String label, UUID turn);

    Optional<UUID> upsertActor(UUID newActor, String owner, UUID feed, String speaker, String name);

    boolean hasOriginal(UUID feed, UUID origin, String body);

    Optional<UUID> insertEvent(UUID newSource, UUID feed, String message, UUID actor, OffsetDateTime at,
                               String body, UUID origin, String channelInput);

    List<UUID> findEvent(UUID feed, String message, UUID actor, OffsetDateTime at, String body, UUID origin);

    int enqueueObserved(UUID newSource, String owner);

    List<IdentityController.Actor> actors(String owner,String query,UUID after);

    List<UUID> findPeople(String owner, UUID a, UUID b);

    boolean hasOtherName(String owner, UUID person, String name);

    int link(String owner, UUID a, UUID b, UUID person, String name);

    int unlink(String owner, UUID a);

    int recheckRoles(String owner, UUID a, UUID b);

    int revokeFeed(String owner, UUID feed);

    int recheckWithdrawnContext(@Param("owner") String owner);

    int bumpOwnerVersion(@Param("owner") String owner);
}
