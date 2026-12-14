package com.linkmind.channel.archive;

import com.linkmind.channel.ChannelMapper.Connection;
import tools.jackson.databind.JsonNode;

/** Read through a configured adapter. No delivery, subscription, read-state or memory side effects. */
public interface ChannelArchive {
    String application();
    JsonNode fetch(Connection connection, Query query);
    /** Explicit owner tool call on an authorized conversation, never background context. */
    default JsonNode fetchForOwner(Connection connection, Query query) { return fetch(connection,query); }
    default java.util.List<String> inspect(Connection connection, Query query, tools.jackson.databind.node.ObjectNode data,
                                               boolean vision) { return java.util.List.of(); }
    enum Kind { THREADS, CONTACTS, STICKERS, MEMBERS, MESSAGES, MESSAGE, ARTICLE, MEDIA }
    record Query(Kind kind, String thread, String search, String cursor, String message, int offset, String author,
                 java.time.Instant from, java.time.Instant until,boolean privateAudience) {}
}
