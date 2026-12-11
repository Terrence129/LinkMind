package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface CollaborationSourcesMapper {
    boolean hasMatter(@Param("owner") String owner, @Param("matter") UUID matter, @Param("label") String label);

    Optional<UUID> insertFeed(@Param("id") UUID id, @Param("owner") String owner, @Param("app") String app,
                              @Param("account") String account, @Param("channel") String channel,
                              @Param("matter") UUID matter, @Param("label") String label, @Param("turn") UUID turn);

    Optional<UUID> upsertActor(@Param("newActor") UUID newActor, @Param("owner") String owner,
                               @Param("feed") UUID feed, @Param("speaker") String speaker,
                               @Param("name") String name);

    boolean hasOriginal(@Param("feed") UUID feed, @Param("origin") UUID origin, @Param("body") String body);

    Optional<UUID> insertEvent(@Param("newSource") UUID newSource, @Param("feed") UUID feed,
                               @Param("message") String message, @Param("actor") UUID actor,
                               @Param("at") OffsetDateTime at, @Param("body") String body,
                               @Param("origin") UUID origin);

    List<UUID> findEvent(@Param("feed") UUID feed, @Param("message") String message, @Param("actor") UUID actor,
                         @Param("at") OffsetDateTime at, @Param("body") String body, @Param("origin") UUID origin);

    int enqueueObserved(@Param("newSource") UUID newSource, @Param("owner") String owner);

    List<UUID> findPeople(@Param("owner") String owner, @Param("a") UUID a, @Param("b") UUID b);

    boolean hasOtherName(@Param("owner") String owner, @Param("person") UUID person, @Param("name") String name);

    int link(@Param("owner") String owner, @Param("a") UUID a, @Param("b") UUID b, @Param("person") UUID person,
             @Param("name") String name);

    int unlink(@Param("owner") String owner, @Param("a") UUID a);

    int recheckRoles(@Param("owner") String owner, @Param("a") UUID a, @Param("b") UUID b);

    int revokeFeed(@Param("owner") String owner, @Param("feed") UUID feed);

    int recheckWithdrawnContext(@Param("owner") String owner);

    int bumpOwnerVersion(@Param("owner") String owner);
}
