package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

class WechatVoiceTest {
    private final ObjectMapper json=new ObjectMapper();

    @Test void playbackUsesNativeTypeInBothDirectionsAndHonorsRecall() {
        var row=json.createObjectNode().put("type",34).put("direction","incoming");
        assertTrue(WechatArchive.actions(row).contains("voice"));
        row.put("direction","outgoing");
        assertTrue(WechatArchive.actions(row).contains("voice"));
        row.putObject("recall");
        assertFalse(WechatArchive.actions(row).contains("voice"));
        var text=json.createObjectNode().put("type",1).put("body","[语音]").put("direction","incoming");
        assertFalse(WechatArchive.actions(text).contains("voice"));
    }

    @Test void voiceNeedsNoBodyAndDoesNotInventAMention() {
        var peer=json.createObjectNode().put("id","friend").put("kind","direct");
        var voice=json.createObjectNode().put("id","m").put("type",34).put("direction","incoming")
                .put("threadId","friend").put("senderId","friend").put("serverId","123");
        var received=WechatMessage.eligible("self","friend","m",peer,voice,false);
        assertNotNull(received);
        assertTrue(received.spoken());
        assertNull(received.text());
        assertTrue(received.withVerifiedSender().transcript("四点").verifiedSender());
        peer.put("kind","group").put("id","g");
        voice.put("threadId","g").put("body","@self").put("transcript","@self");
        assertNull(WechatMessage.eligible("self","g","m",peer,voice,false));
        assertFalse(WechatMessage.eligible("self","g","m",peer,voice,true).addressed());
        voice.putObject("recall");
        assertNull(WechatMessage.eligible("self","g","m",peer,voice,true));
    }

    private ObjectNode job() {
        var job=json.createObjectNode().put("accountId","account").put("threadId","room").put("id","job")
                .put("kind","send").put("state","accepted").put("sourceId","source").put("serverMessageId","101");
        var result=job.putObject("result").put("profileProjection","complete");
        result.putArray("messageIds").add("two").add("one");
        var chunks=result.putArray("chunks");
        chunks.addObject().put("index",0).put("state","accepted").put("serverMessageId","101");
        chunks.addObject().put("index",1).put("state","accepted").put("serverMessageId","102");
        return job;
    }

    private DeliveryReceipt check(JsonNode job) {
        return WechatVoiceReceipt.verify(id->json.createObjectNode().put("id",id).put("accountId","account")
                .put("threadId","room").put("direction","outgoing").put("type",34)
                .put("serverId","one".equals(id)?"101":"102"),json,"account","room","source","job",job);
    }

    @Test void requiresMatchingLocalOutboundRecordsForEveryChunk() {
        var ok=check(job());
        assertEquals("ACCEPTED",ok.state());
        assertNull(ok.serverId());
        assertEquals("one",json.readTree(ok.evidence()).at("/items/0/messageId").asString());
        var partial=job();
        ((ObjectNode)partial.at("/result/chunks/1")).put("state","needs_review").remove("serverMessageId");
        ((ObjectNode)partial.path("result")).putArray("messageIds").add("one");
        var receipt=check(partial);
        assertEquals("UNKNOWN",receipt.state());
        assertEquals(1,json.readTree(receipt.evidence()).path("verified").asInt());
        assertTrue(json.readTree(receipt.evidence()).path("partial").asBoolean());
        var pending=job();
        ((ObjectNode)pending.path("result")).put("profileProjection","pending");
        assertEquals("DISPATCHED",check(pending).state());
        ((ObjectNode)pending.path("result")).put("profileProjection","unknown");
        assertEquals("UNKNOWN",check(pending).state());
    }

    @Test void laterPollingCannotHideMissingOrReassignedSegments() {
        var partial=job();
        ((ObjectNode)partial.at("/result/chunks/1")).put("state","needs_review").remove("serverMessageId");
        ((ObjectNode)partial.path("result")).putArray("messageIds").add("one");
        var previous=json.readTree(check(partial).evidence());
        var shorter=job();
        var result=(ObjectNode)shorter.path("result");
        result.putArray("messageIds").add("one");
        result.putArray("chunks").addObject().put("index",0).put("state","accepted").put("serverMessageId","101");
        var apparent=check(shorter);
        assertEquals("ACCEPTED",apparent.state());
        var stillMissing=WechatVoiceReceipt.reconcile(json,previous,apparent);
        assertEquals("UNKNOWN",stillMissing.state());
        assertNull(stillMissing.evidence());
        var reversed=job();
        ((ObjectNode)reversed.at("/result/chunks/0")).put("serverMessageId","102");
        ((ObjectNode)reversed.at("/result/chunks/1")).put("serverMessageId","101");
        assertEquals("UNKNOWN",WechatVoiceReceipt.reconcile(json,previous,check(reversed)).state());
        assertEquals("ACCEPTED",WechatVoiceReceipt.reconcile(json,previous,check(job())).state());
    }

    @Test void foreignOrInconsistentEvidenceNeverBecomesAcceptance() {
        for (var field : new String[]{"accountId","threadId","sourceId","id","kind"})
            assertEquals("UNKNOWN",check(job().put(field,"other")).state());
        var duplicate=job();
        ((ObjectNode)duplicate.at("/result/chunks/1")).put("serverMessageId","101");
        assertEquals("UNKNOWN",check(duplicate).state());
        var missing=job();
        ((ObjectNode)missing.path("result")).putArray("messageIds").add("one");
        assertEquals("UNKNOWN",check(missing).state());
        var skipped=job();
        ((ObjectNode)skipped.at("/result/chunks/1")).put("index",2);
        assertEquals("UNKNOWN",check(skipped).state());
    }
}
