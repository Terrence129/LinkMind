package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelTools;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ChannelContractTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void threadOnlyAdapterCannotAcquireSendingOrNativeReplyCapabilities() {
        var features = new ChannelTools.Features("thread-only", Set.of(), Set.of());
        var tools = new ChannelTools(json, List.of(features, WechatChannel.messagingFeatures()));
        assertFalse(tools.hasActions("thread-only"));
        assertFalse(tools.supports("thread-only", "TEXT"));
        assertFalse(tools.nativeReply("thread-only", "QUOTE"));
        assertFalse(tools.decision("thread-only", false).parameters().toString().contains("QUOTE"));
        assertTrue(tools.nativeReply("wechat", "QUOTE_AND_MENTION"));
        assertTrue(tools.supports("wechat", "TEXT"));
        assertFalse(tools.decision("wechat", true).parameters().toString().contains("MENTION"));
        assertFalse(tools.supports("unregistered", "TEXT"));
    }

    @Test
    void nativeMentionsUseUtf16AndRespectTheLiteralMessage() {
        var ids = json.createArrayNode().add("first").add("second");
        var body = json.createObjectNode().put("text", "📌 @小王 还有 @May 请确认");
        WechatDispatch.mentions(body, ids, List.of("小王","May"), false, false);
        assertEquals("📌 @小王\u2005还有 @May\u2005请确认", body.get("text").asString());
        var positions = body.path("mentions").path("positions");
        assertEquals(3, positions.path(0).path("start").asInt());
        assertEquals(7, positions.path(0).path("end").asInt());
        assertEquals(10, positions.path(1).path("start").asInt());
        assertEquals(15, positions.path(1).path("end").asInt());
        assertThrows(IllegalArgumentException.class, () -> WechatDispatch.mentions(
                json.createObjectNode().put("text","do not modify"), ids, List.of("小王","May"), false, true));
    }

    @Test
    void profileWritesDoNotInvalidateUnchangedQuotesButEditedTailsDo() {
        var original = json.createObjectNode().put("body","x".repeat(750)).put("version","profile A");
        var digest = WechatArchive.fingerprint(original);
        assertEquals(digest, WechatArchive.fingerprint(original.put("version","profile B")));
        assertNotEquals(digest, WechatArchive.fingerprint(original.put("body","x".repeat(749)+"!")));
    }

    @Test
    void observationCannotPromoteAQuotedOrTypedMentionToAReply() {
        var thread=json.createObjectNode().put("id","a").put("kind","group");
        var message=json.createObjectNode().put("id","1").put("threadId","a").put("direction","incoming")
                .put("senderId","peer").put("type",49).put("body","@assistant");
        message.putObject("mentions").put("state","known").put("self",false);
        message.putObject("quote").put("state","embedded").put("type",1)
                .put("embeddedText","LinkMind-12345678-1234-1234-1234-123456789abc");
        assertNull(WechatMessage.eligible("assistant","a","1",thread,message,false));
        var observed=WechatMessage.eligible("assistant","a","1",thread,message,true);
        assertFalse(observed.addressed());
        assertNull(observed.quote());
        assertNull(WechatMessage.eligible("assistant","b","1",thread,message,true));
    }

    @Test
    void receiptForTheWrongDestinationOrWithoutProofIsNotSuccess() {
        var result=json.createObjectNode().put("id","op").put("destination","other").put("state","accepted");
        assertEquals("UNKNOWN", WechatChannel.receiptFor("mine",result).state());
        result.put("destination","mine");
        assertEquals("UNKNOWN", WechatChannel.receiptFor("mine",result).state());
        assertEquals("ACCEPTED", WechatChannel.receiptFor("mine",result.put("serverId","9999999999999999999999")).state());
    }
}
