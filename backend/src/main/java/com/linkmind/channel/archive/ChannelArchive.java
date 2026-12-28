package com.linkmind.channel.archive;

import com.linkmind.channel.ChannelMapper.Connection;
import tools.jackson.databind.JsonNode;

/** Read through a configured adapter. No delivery, subscription, read-state or memory side effects. */
public interface ChannelArchive {
    String application();
    default boolean multipleAttachments() { return false; }
    JsonNode fetch(Connection connection, Query query);
    /** Owner lookup or explicitly enabled observation. Ordinary conversation context always uses fetch(). */
    default JsonNode fetchForOwner(Connection connection, Query query) { return fetch(connection,query); }
    default java.util.List<String> inspect(Connection connection, Query query, tools.jackson.databind.node.ObjectNode data,
                                               boolean vision) { return java.util.List.of(); }
    default java.util.Optional<com.linkmind.media.MediaReader.Result> quotedMedia(
            Connection connection, Query current, JsonNode background, boolean vision) {
        return java.util.Optional.empty();
    }
    default com.linkmind.channel.ChannelEndpoint.Picture portrait(Connection connection, Query query) {
        throw new IllegalArgumentException();
    }
    enum Kind { AVATAR, THREADS, CONTACTS, STICKERS, MEMBERS, MESSAGES, MESSAGE, ARTICLE, MEDIA, PROFILE, POSTS, POST_IMAGE;
        boolean directory() { return this==THREADS || this==CONTACTS || this==STICKERS; }
        boolean personal() { return this==AVATAR || social(); }
        public boolean social() { return this==PROFILE || this==POSTS || this==POST_IMAGE; }
    }
    record Query(Kind kind, String thread, String search, String cursor, String message, int offset, String author,
                 java.time.Instant from, java.time.Instant until,boolean privateAudience,String receivedSender,boolean imageOnly,Integer attachment) {
        public Query(Kind kind,String thread,String search,String cursor,String message,int offset,String author,
                     java.time.Instant from,java.time.Instant until,boolean privateAudience) {
            this(kind,thread,search,cursor,message,offset,author,from,until,privateAudience,null,false,null);
        }
    }
}
