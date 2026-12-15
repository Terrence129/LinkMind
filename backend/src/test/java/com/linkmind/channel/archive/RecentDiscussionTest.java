package com.linkmind.channel.archive;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper.Trigger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RecentDiscussionTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ChannelInbox.Incoming message = new Message("here", "anchor", OffsetDateTime.parse("2026-12-13T01:02:03Z"));

    private record Message(String thread, String id, OffsetDateTime occurredAt) implements ChannelInbox.Incoming {
        public String kind() { return "group"; }
        public String title() { return "group"; }
        public String sender() { return "person"; }
        public String text() { return "question"; }
        public String quote() { return null; }
        public Trigger trigger() { return Trigger.MENTION; }
    }

    @Test
    void onlyPriorVisibleMessagesInTheSameThreadAreUsed() {
        var page = json.readTree("""
                [{"threadId":"here","id":"after","createdAt":"2026-12-13T01:02:03Z","body":"after"},
                 {"threadId":"here","id":"anchor"},
                 {"threadId":"here","id":"future","createdAt":"2026-12-13T01:02:04Z","body":"future"},
                 {"threadId":"here","id":"2","createdAt":"2026-12-13T01:02:02Z","body":"new"},
                 {"threadId":"here","id":"2","createdAt":"2026-12-13T01:02:02Z","body":"duplicate"},
                 {"threadId":"elsewhere","id":"x","createdAt":"2026-12-13T01:02:01Z","body":"other"},
                 {"threadId":"here","id":"r","createdAt":"2026-12-13T01:02:01Z","body":"removed","unavailable":true},
                 {"threadId":"here","id":"m","createdAt":"2026-12-13T01:02:01Z","media":true},
                 {"threadId":"here","id":"1","createdAt":"2026-12-13T01:02:00Z","body":"old"}]
                """);
        assertEquals(List.of("old","new"), RecentDiscussion.before(page, message, false).stream()
                .map(RecentDiscussion.Line::text).toList());
        assertEquals(3, RecentDiscussion.before(page, message, true).size());
        assertTrue(RecentDiscussion.before(page, new Message("here","absent",message.occurredAt()), true).isEmpty());
    }

    @Test
    void quoteIdentifiesTheOriginalAttachmentNotTheLatestOne() {
        var rows=json.readTree("""
                [{"threadId":"here","id":"anchor","quotedServerId":"81"},
                 {"threadId":"elsewhere","id":"wrong","serverId":"81","media":true,"createdAt":"2026-12-13T01:02:02Z"},
                 {"threadId":"here","id":"latest","serverId":"82","media":true,"createdAt":"2026-12-13T01:02:02Z"},
                 {"threadId":"here","id":"original","serverId":"81","media":true,"createdAt":"2026-12-13T01:02:01Z"}]
                """);
        var lines=RecentDiscussion.before(rows,message,true);
        assertEquals(List.of("original"),lines.stream().filter(RecentDiscussion.Line::quoted).map(RecentDiscussion.Line::id).toList());
        assertTrue(RecentDiscussion.before(rows,message,false).isEmpty());
    }

    @Test
    void boundedByCountAndUnicodeCodePoints() {
        var page = json.createArrayNode();
        page.addObject().put("threadId","here").put("id","anchor");
        for (int i=0; i<15; i++)
            page.addObject().put("threadId","here").put("id","m"+i).put("createdAt","2026-12-13T01:02:00Z").put("body","short");
        assertEquals(10, RecentDiscussion.before(page, message, false).size());
        page.insert(1, json.createObjectNode().put("threadId","here").put("id","long")
                .put("createdAt","2026-12-13T01:02:00Z").put("body","🌏".repeat(2001)));
        var lines = RecentDiscussion.before(page, message, false);
        assertEquals(1, lines.size());
        assertEquals("🌏".repeat(2000), lines.getFirst().text());
    }
}
