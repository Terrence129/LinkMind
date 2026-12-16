package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface CollaborationSourcesMapper {
    record Membership(UUID actor,UUID room,String title) {}

    @org.apache.ibatis.annotations.Select("""
        SELECT DISTINCT p.actor_id,h.conversation_id,h.title
        FROM memory_social_presence p JOIN channel_thread h ON h.conversation_id=p.matter_id AND h.owner_id=p.owner_id
        WHERE p.owner_id=#{owner} AND h.kind='group' AND h.available AND NOT p.owner_speaker AND NOT p.assistant_speaker
        ORDER BY h.title,h.conversation_id
        """)
    List<Membership> groups(String owner);

    boolean hasMatter(String owner, UUID matter, String label);

    Optional<UUID> insertFeed(UUID id, String owner, String app, String account, String channel, UUID matter,
                              String label, UUID turn);

    Optional<UUID> upsertActor(UUID newActor, String owner, UUID feed, String speaker, String name);

    boolean hasOriginal(UUID feed, UUID origin, String body);

    Optional<UUID> insertEvent(UUID newSource, UUID feed, String message, UUID actor, OffsetDateTime at,
                               String body, UUID origin, String channelInput);

    List<UUID> findEvent(UUID feed, String message, UUID actor, OffsetDateTime at, String body, UUID origin);

    int enqueueObserved(UUID newSource, String owner);

    List<IdentityController.Actor> actors(String owner,String query,UUID after,boolean directory);

    UUID directoryActor(String owner, CollaborationSources.Contact contact);

    List<UUID> findPeople(String owner, UUID a, UUID b, boolean firstVerified, boolean secondVerified);

    boolean hasOtherName(String owner, UUID person, String name);

    int link(String owner, UUID a, UUID b, UUID person, String name);

    @org.apache.ibatis.annotations.Select("""
        SELECT b.id FROM memory_social_actor a JOIN memory_social_actor b
          ON a.owner_id=b.owner_id AND a.person_id=b.person_id AND b.id<>a.id
        WHERE a.owner_id=#{owner} AND a.id=#{actor} LIMIT 2
        """)
    List<UUID> peers(String owner,UUID actor);

    int unlink(String owner, UUID a,UUID b);

    int recheckRoles(String owner, UUID a, UUID b);

    int revokeFeed(String owner, UUID feed);

    int recheckWithdrawnContext(@Param("owner") String owner);

    int bumpOwnerVersion(@Param("owner") String owner);
}
