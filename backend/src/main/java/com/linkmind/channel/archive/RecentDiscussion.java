package com.linkmind.channel.archive;

import com.linkmind.channel.ChannelInbox.Incoming;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/** One bounded page, outside the inbox transaction. Never advances the cursor or wakes a subscription. */
@Component
public record RecentDiscussion(ChannelMapper channels, ArchiveTools archives, ObjectMapper json) {
    public record Window(UUID resource, boolean ownerOnly, List<Line> lines) {}
    public record Line(String id, String threadId, String sender, String time, String text, boolean media, boolean quoted) {}

    public Window read(Connection connection, Incoming message) {
        if (message == null || !message.addressed() || !"group".equals(message.kind())) return null;
        String owner = connection.ownerId();
        var resource = channels.thread(owner,connection.id(),message.thread()).filter(ChannelMapper.Thread::available).orElse(null);
        if (resource == null || !"group".equals(resource.kind())) return null;
        var access = channels.access(owner, resource.conversationId()).orElseThrow();
        boolean ownerOnly = !access.history();
        if (ownerOnly && (!message.verifiedSender() || !Boolean.TRUE.equals(access.ownerRequests())
                || channels.ownerLink(owner,connection.id()).filter(link -> link.identifies(message.sender())).isEmpty())) return null;
        var grants = channels.permissions(owner,connection.id()).orElseThrow();
        if (grants.version() != connection.version() || (ownerOnly && !grants.archiveRead())) return null;
        var watches = channels.watches(resource.conversationId());
        if (watches.isEmpty() ? !grants.receiveReplies() : watches.stream().filter(w -> w.replyScope()!=null).count()!=1)
            return null;
        var query = json.createObjectNode().put("kind", "MESSAGES").put("thread", message.thread());
        try {
            var grant = archives.resolve(owner, resource.conversationId(), ownerOnly ? "MAIN" : "EXTERNAL", query);
            if (grant.connection().version() != connection.version() || !grant.binding().equals(grants.connection())) return null;
            var page = archives.context(grant);
            var lines = before(page.path("items"), message, grants.mediaRead());
            if (!ownerOnly && !lines.isEmpty()) {
                // Do not put an owner task back into shared history via the native recent page.
                var references=json.createObjectNode();
                for (var line:lines) references.put(line.id(),line.id());
                for (var row:page.path("items")) {
                    String id=row.path("id").asString("");
                    if (references.has(id) && row.hasNonNull("serverId"))
                        references.put(id,row.path("serverId").asString());
                }
                var hidden=channels.ownerExchangeMessages(connection.id(),message.thread(),json.writeValueAsString(references));
                lines=lines.stream().filter(line->!hidden.contains(line.id())).toList();
            }
            return lines.isEmpty() ? null : new Window(resource.conversationId(), ownerOnly, lines);
        } catch (RuntimeException unavailable) {
            // Optional context must never block admission when the archive is unavailable.
            return null;
        }
    }

    static List<Line> before(JsonNode rows, Incoming message, boolean mediaRead) {
        var lines = new ArrayList<Line>();
        var seen = new HashSet<String>();
        int remaining = 2000;
        boolean anchored = false;
        String quoted = null;
        for (var row : rows) {
            String id = row.path("id").asString("");
            if (!message.thread().equals(row.path("threadId").asString("")) || id.isBlank() || !seen.add(id)) continue;
            if (id.equals(message.id())) {
                if (!row.path("unavailable").asBoolean(false)) quoted=row.path("quotedServerId").asString(null);
                anchored = true;
                continue;
            }
            if (!anchored || row.path("unavailable").asBoolean(false)) continue;
            String time = row.path("createdAt").asString("");
            try {
                if (message.occurredAt() != null && OffsetDateTime.parse(time).isAfter(message.occurredAt())) continue;
            } catch (DateTimeParseException invalid) {
                continue;
            }
            String text = row.path("body").asString("").strip();
            boolean media = mediaRead && row.path("media").asBoolean(false);
            if (text.isEmpty() && !media) continue;
            int length = Math.min(remaining, text.codePointCount(0, text.length()));
            lines.add(new Line(id, message.thread(), row.path("senderId").asString(""), time, text.substring(0, text.offsetByCodePoints(0, length)),
                    media, media && quoted!=null && quoted.equals(row.path("serverId").asString(null))));
            remaining -= length;
            if (lines.size() == 10 || remaining == 0) break;
        }
        return List.copyOf(lines.reversed());
    }
}
