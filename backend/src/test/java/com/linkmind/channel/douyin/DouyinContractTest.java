package com.linkmind.channel.douyin;

import com.linkmind.channel.ChannelMapper;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DouyinContractTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ChannelMapper.Connection connection = new ChannelMapper.Connection(
            "owner","10001","10009",true,4,0,"model","id","douyin","抖音",UUID.randomUUID());

    private ObjectNode message() {
        return json.createObjectNode().put("thread","70001").put("kind","group")
                .put("title","聚餐群").put("sender","20002").put("id","30003")
                .put("outgoing",false).put("createdAt","2026-12-13T04:00:00Z")
                .put("mentioned",true).put("text","周六午餐");
    }

    @Test
    void nativeMentionRequiresTextAndAnIncomingSender() {
        assertEquals(ChannelMapper.Trigger.MENTION,DouyinMessage.read(message(),connection,null).trigger());
        for (var sender : new String[]{"10001","10009","", "20002.0"}) {
            assertNull(DouyinMessage.read(message().put("sender",sender),connection,null));
        }
        assertNull(DouyinMessage.read(message().put("outgoing",true),connection,null));
        assertNull(DouyinMessage.read(message().put("incomplete",true),connection,null));
    }

    @Test
    void cardsCannotImpersonateMentionsOrUseRoundedNumericIds() {
        var event=message();
        var share=json.createObjectNode().put("id","7391234567890123456").put("author","9007199254740993");
        event.set("share",share);
        var parsed=DouyinMessage.read(event,connection,null);
        assertEquals(ChannelMapper.Trigger.OBSERVE,parsed.trigger());
        assertEquals("7391234567890123456",parsed.share().id());
        assertEquals("9007199254740993",parsed.share().author());
        share.put("id",7391234567890123456L);
        assertNull(DouyinMessage.read(event,connection,null));
    }

    @Test
    void onlyCorrelatedNumericReceiptFieldsCrossTheBridge() {
        var id=UUID.randomUUID();
        var row=json.createObjectNode().put("operation",id.toString()).put("state","FAILED")
                .put("account","10001").put("thread","70001").put("send","client")
                .put("statusCode",3).put("checkCode",10509).put("statusMsg","private");
        var result=DouyinDelivery.result(row,id,"10001","70001");
        assertEquals(json.createObjectNode().put("statusCode",3).put("checkCode",10509),json.readTree(result.evidence()));
        assertNull(DouyinDelivery.result(row,id,"10001","70002").evidence());
        assertNull(DouyinDelivery.result(row.put("statusCode","private").put("checkCode",1.1),id,"10001","70001").evidence());
    }

    @Test
    void receiptMustBelongToTheExactAccountOperationAndDestination() {
        var id=UUID.randomUUID();
        var row=json.createObjectNode().put("operation",id.toString()).put("state","ACCEPTED")
                .put("account","10001").put("thread","70001").put("send","client").put("server","888");
        assertEquals("ACCEPTED",DouyinDelivery.result(row,id,"10001","70001").state());
        assertEquals("UNKNOWN",DouyinDelivery.result(row,UUID.randomUUID(),"10001","70001").state());
        assertEquals("UNKNOWN",DouyinDelivery.result(row,id,"10002","70001").state());
        assertEquals("UNKNOWN",DouyinDelivery.result(row,id,"10001","70002").state());
        assertEquals("UNKNOWN",DouyinDelivery.result(row.put("pendingReview",true),id,"10001","70001").state());
        assertEquals("UNKNOWN",DouyinDelivery.result(row.put("pendingReview",false).put("server",""),id,"10001","70001").state());
        assertEquals("FAILED",DouyinDelivery.result(row.put("state","FAILED"),id,"10001","70001").state());
        row.put("webBlocked",true).put("webIssue","AUTH");
        assertEquals("CANCELLED",DouyinDelivery.result(row,id,"10001","70001").state());
        assertEquals("UNKNOWN",DouyinDelivery.result(row.put("state","UNKNOWN"),id,"10001","70001").state());
        assertEquals("ACCEPTED",DouyinDelivery.result(row.put("state","ACCEPTED").put("server","888"),id,"10001","70001").state());
    }
}
