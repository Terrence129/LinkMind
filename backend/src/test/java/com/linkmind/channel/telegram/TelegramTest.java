package com.linkmind.channel.telegram;

import com.linkmind.channel.ChannelMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TelegramTest {
    private final ObjectMapper json=new ObjectMapper();
    private final ChannelMapper.Connection c=new ChannelMapper.Connection("owner","12345","LinkBot",true,1,0,
            "fixture","test","telegram","Telegram",UUID.randomUUID());

    private ObjectNode message() {
        var m=json.createObjectNode().put("message_id",8).put("date",1000).put("text","🚀 @LinkBot");
        m.putObject("chat").put("type","supergroup").put("id",-7).put("title","协作");
        m.putObject("from").put("id",51).put("is_bot",false).put("first_name","发言人");
        m.putArray("entities").addObject().put("type","mention").put("offset",3).put("length",8);
        return m;
    }

    @Test void platformEntityAndActualSenderOnly() {
        var m=message();
        assertEquals(ChannelMapper.Trigger.MENTION,TelegramMessage.read(m,c,null).trigger());
        m.put("text","🚀 @SomeBot");
        assertEquals(ChannelMapper.Trigger.OBSERVE,TelegramMessage.read(m,c,null).trigger());
        m.put("text","🚀 @LinkBot").putObject("sender_chat").put("id",-7);
        assertNull(TelegramMessage.read(m,c,null));
        m.remove("sender_chat");
        m.putObject("forward_origin").put("type","user");
        assertNull(TelegramMessage.read(m,c,null));
        m.remove("forward_origin");
        m.putObject("chat").put("type","private").put("id",52);
        assertNull(TelegramMessage.read(m,c,null));
    }

    @Test void preserveTopicAndNativeQuote() {
        var m=message().put("is_topic_message",true);
        assertNull(TelegramMessage.thread(m));
        m.put("message_thread_id",73);
        var source=TelegramMessage.read(m,c,null);
        assertEquals("-7:73",source.thread());
        var row=new TelegramStore.Row(source.thread(),8,"51","发言人",source.text(),source.occurredAt(),false,null,null,null);
        var delivery=new TelegramDelivery(null,null,null,null,null,null,null,json,null,null,null);
        var body=delivery.payload(source.thread(),"确认","QUOTE_AND_MENTION",row);
        assertEquals(-7,body.path("chat_id").asLong());
        assertEquals(73,body.path("message_thread_id").asInt());
        assertEquals(8,body.path("reply_parameters").path("message_id").asInt());
        assertFalse(body.path("reply_parameters").path("allow_sending_without_reply").asBoolean(true));
        assertEquals("tg://user?id=51",body.path("entities").get(0).path("url").asString());
        var voice=delivery.voiceFields(body);
        assertEquals("@发言人",voice.path("text").asString());
        assertEquals(body.path("entities"),voice.path("entities"));
        assertEquals(body.path("reply_parameters"),voice.path("reply_parameters"));
        assertEquals(73,voice.path("message_thread_id").asInt());
        assertTrue(body.path("text").asString().endsWith("确认"));
        var onlyVoice=delivery.voiceFields(delivery.payload(source.thread(),"完整说稿","QUOTE",row));
        assertFalse(onlyVoice.has("text"));
        assertEquals(8,onlyVoice.at("/reply_parameters/message_id").asInt());
    }

    @Test void captionOffsetIsIndependentOfLocalAttachmentLabel() {
        var m=message();
        m.set("caption",m.remove("text"));
        m.set("caption_entities",m.remove("entities"));
        m.putArray("photo").addObject().put("file_id","file-only");
        var media=TelegramMessage.read(m,c,null);
        assertEquals(ChannelMapper.Trigger.MENTION,media.trigger());
        assertEquals("jpeg",media.media());
        assertFalse(media.text().contains("file-only"));
        assertEquals(media,json.readValue(json.writeValueAsString(media),TelegramMessage.class));
    }

    @Test void sameThreadQuoteCarriesContextWithoutChangingWhoIsAddressed() {
        var m=message();
        var original=m.putObject("reply_to_message").put("message_id",7).put("text","请和 @ExampleBot 聊聊");
        original.set("chat",m.get("chat"));
        original.putObject("from").put("id",52).put("first_name","小林");
        var incoming=TelegramMessage.read(m,c,null);
        assertEquals(ChannelMapper.Trigger.MENTION,incoming.trigger());
        assertEquals("51",incoming.sender());
        assertFalse(incoming.mentionsOthers());
        assertNull(incoming.referenceServerId());
        assertEquals("请和 @ExampleBot 聊聊",incoming.quote());
        assertEquals("小林",incoming.reply().sender());
        assertEquals(incoming,json.readValue(json.writeValueAsString(incoming),TelegramMessage.class));
        m.putObject("quote").put("text","@ExampleBot");
        assertEquals("@ExampleBot",TelegramMessage.read(m,c,null).quote());
        m.putObject("quote").put("text","伪造的片段");
        assertEquals(incoming.quote(),TelegramMessage.read(m,c,null).quote());
        original.remove("text");
        original.putArray("photo").addObject().put("file_id","private-file");
        assertEquals("[引用图片]",TelegramMessage.read(m,c,null).quote());
        original.put("caption","图表说明");
        assertEquals("图表说明",TelegramMessage.read(m,c,null).quote());
        original.put("caption","图".repeat(3999)+"🚀结束");
        assertEquals("图".repeat(3999)+"🚀",TelegramMessage.read(m,c,null).quote());
    }

    @Test void noQuoteLeakAcrossTopicsOrThroughPairingCodes() {
        var m=message().put("is_topic_message",true).put("message_thread_id",73);
        var original=m.putObject("reply_to_message").put("message_id",7).put("text","其他话题")
                .put("is_topic_message",true).put("message_thread_id",74);
        original.set("chat",m.get("chat"));
        assertEquals("[引用内容不可用]",TelegramMessage.read(m,c,null).quote());
        original.put("message_thread_id",73);
        m.putObject("external_reply").put("message_id",7);
        assertEquals("[引用内容不可用]",TelegramMessage.read(m,c,null).quote());
        m.remove("external_reply");
        var code="LinkMind-"+UUID.randomUUID();
        original.put("text",code);
        m.putObject("quote").put("text",code.substring(5));
        assertEquals("[引用内容不可用]",TelegramMessage.read(m,c,null).quote());
        m.putObject("chat").put("type","private").put("id",51);
        m.remove("message_thread_id");
        m.remove("is_topic_message");
        original.set("chat",m.get("chat"));
        original.remove("message_thread_id");
        original.remove("is_topic_message");
        original.put("text","私聊里的原文");
        var direct=TelegramMessage.read(m,c,null);
        assertEquals(ChannelMapper.Trigger.DIRECT,direct.trigger());
        assertEquals("私聊里的原文",direct.quote());
    }

    @Test void nativeTargetNeedsAUniqueTelegramIdentityAndAnExplicitAddressInTheReply() {
        var m=message().put("text","🚀 @LinkBot 问问小陈");
        var entities=(tools.jackson.databind.node.ArrayNode)m.get("entities");
        var target=entities.addObject().put("type","text_mention").put("offset",14).put("length",2);
        target.putObject("user").put("id",72).put("first_name","小陈");
        var msg=TelegramMessage.read(m,c,null);
        assertTrue(msg.mentionsOthers());
        assertEquals(72L,msg.targets().get("@小陈"));
        var delivery=new TelegramDelivery(null,null,null,null,null,null,null,json,null,null,null);
        var media=new TelegramMedia(null,null,null,null,null,json,null);
        var row=new TelegramStore.Row(msg.thread(),8,msg.sender(),msg.senderName(),msg.text(),msg.occurredAt(),false,
                null,null,media.context(msg.reply(),msg.targets()));
        String answer="🚀 @小陈 @OtherHelperBot 你们的意见呢？";
        var body=delivery.payload("-7",answer,"QUOTE",row);
        assertEquals(answer,body.path("text").asString());
        assertEquals(8,body.path("reply_parameters").path("message_id").asInt());
        var link=body.path("entities").get(0);
        assertEquals("tg://user?id=72",link.path("url").asString());
        assertEquals(3,link.path("offset").asInt());
        assertEquals(3,link.path("length").asInt());
        assertFalse(delivery.payload("-7","小陈怎么说？",null,row).has("entities"));
        assertFalse(delivery.payload("-7","@小陈同学 你好",null,row).has("entities"));
        assertFalse(delivery.payload("-8",answer,null,row).has("entities"));
        m.put("text","🚀 @LinkBot 问问小陈和小陈");
        entities.addObject().put("type","text_mention").put("offset",17).put("length",2)
                .putObject("user").put("id",73).put("first_name","小陈");
        assertTrue(TelegramMessage.read(m,c,null).targets().isEmpty());
    }

    @Test void onlyTelegramReturnedEntitiesConfirmMentionsInTextOrCaptions() {
        var delivery=new TelegramDelivery(null,null,null,null,null,null,null,json,null,null,null);
        String text="🚀 @Alice @SomeBot @Other";
        var result=json.createObjectNode();
        assertNull(delivery.mentionEvidence(result,text,false));
        var entities=result.putArray("entities");
        entities.addObject().put("type","mention").put("offset",3).put("length",6);
        entities.addObject().put("type","mention").put("offset",10).put("length",8);
        entities.addObject().put("type","text_link").put("offset",19).put("length",6);
        entities.addObject().put("type","mention").put("offset",30).put("length",9);
        var confirmed=delivery.mentionEvidence(result,text,false);
        assertTrue(confirmed.contains("@Alice") && confirmed.contains("@SomeBot"));
        assertFalse(confirmed.contains("@Other"));
        assertNull(delivery.mentionEvidence(result,text,true));
        result.set("caption_entities",entities);
        assertEquals(confirmed,delivery.mentionEvidence(result,text,true));
    }

    @Test void rejectInvalidCredentialBeforeTransport() {
        var api=new TelegramApi(null,null,json);
        var failure=assertThrows(TelegramApi.Failure.class,()->api.identify("invalid/secret"));
        assertFalse(failure.toString().contains("secret"));
        assertFalse(new TelegramSession.Credential("secret",false).toString().contains("secret"));
    }

    // Only getMe and getWebhookInfo. Never poll, change the webhook, or deliver a message.
    @Test @EnabledIfEnvironmentVariable(named="LINKMIND_TELEGRAM_PROBE",matches="1")
    void realIdentity() throws IOException {
        var properties=new Properties();
        try (var input=Files.newBufferedReader(Path.of("../.env.local"))) { properties.load(input); }
        String key=properties.getProperty("TELEGRAM_BOT_TOKEN").strip();
        var me=new TelegramApi(null,null,json).identify(key);
        assertTrue(me.path("is_bot").asBoolean(false));
        assertFalse(me.path("username").asString("").isEmpty());
    }
}
