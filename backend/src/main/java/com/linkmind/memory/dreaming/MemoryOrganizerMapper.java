package com.linkmind.memory.dreaming;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Mapper
interface MemoryOrganizerMapper {
    Optional<ClaimedJob> claim(@Param("owners") Set<String> owners, @Param("claim") UUID claim);

    Optional<String> sourceStatement(@Param("owner") String owner, @Param("item") UUID item,
                                     @Param("revision") int revision);

    List<Entry> targets(@Param("owner") String owner, @Param("item") UUID item, @Param("revision") int revision,
                        @Param("related") String related);

    Integer lockClaim(@Param("item") UUID item, @Param("revision") int revision, @Param("claim") UUID claim);

    int copyEvidence(@Param("owner") String owner, @Param("item") UUID item, @Param("revision") int revision,
                     @Param("target") UUID target);

    Integer readableTarget(@Param("owner") String owner, @Param("target") UUID target);

    int redirectRevision(@Param("item") UUID item, @Param("revision") int revision, @Param("target") UUID target);

    int removeApplicability(@Param("item") UUID item, @Param("revision") int revision);

    int retireItem(@Param("owner") String owner, @Param("item") UUID item);

    int bumpOwnerVersion(@Param("owner") String owner);

    int finish(@Param("item") UUID item, @Param("revision") int revision, @Param("claim") UUID claim);

    int retry(@Param("item") UUID item, @Param("revision") int revision, @Param("claim") UUID claim,
              @Param("reason") String reason);

    record ClaimedJob(UUID item, int revision, String owner, UUID claim, String provider, String model,
                      String configuration) {}
    record Entry(UUID itemId, String statement) {}
}
