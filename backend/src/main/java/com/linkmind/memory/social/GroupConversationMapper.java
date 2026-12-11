package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface GroupConversationMapper {
    List<HistoryRow> recentReplies(@Param("owner") String owner, @Param("feed") UUID feed,
                                   @Param("source") UUID source);

    int saveReply(@Param("source") UUID source, @Param("feed") UUID feed, @Param("answer") String answer,
                  @Param("deps") String deps);

    Optional<ReplyRow> cachedReply(@Param("source") UUID source, @Param("feed") UUID feed);

    List<SourceRow> sourceText(@Param("owner") String owner, @Param("feed") UUID feed, @Param("id") UUID id);

    Optional<FrameRow> frame(@Param("owner") String owner, @Param("feed") UUID feed, @Param("source") UUID source);

    record HistoryRow(String answer, String deps, String speaker) {}
    record ReplyRow(String answer, String deps) {}
    record SourceRow(String version, String text) {}
    record FrameRow(String speaker, String provider, String model, String configuration) {}
}
