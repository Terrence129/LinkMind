package com.linkmind.memory.social;

import org.apache.ibatis.annotations.Mapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Mapper
interface GroupConversationMapper {
    List<HistoryRow> recentReplies(String owner, UUID feed, UUID source);

    int saveReply(UUID source, UUID feed, String answer, String deps);

    Optional<ReplyRow> cachedReply(UUID source, UUID feed);

    List<SourceRow> sourceText(String owner, UUID feed, UUID id);

    Optional<FrameRow> frame(String owner, UUID feed, UUID source);

    record HistoryRow(String answer, String deps, String speaker) {}
    record ReplyRow(String answer, String deps) {}
    record SourceRow(String version, String text) {}
    record FrameRow(String speaker, String provider, String model, String configuration) {}
}
