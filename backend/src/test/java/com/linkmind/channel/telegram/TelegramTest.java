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
        var delivery=new TelegramDelivery(null,null,null,null,null,null,null,json,null,null);
        var body=delivery.payload(source.thread(),"确认","QUOTE_AND_MENTION",row);
        assertEquals(-7,body.path("chat_id").asLong());
        assertEquals(73,body.path("message_thread_id").asInt());
        assertEquals(8,body.path("reply_parameters").path("message_id").asInt());
        assertFalse(body.path("reply_parameters").path("allow_sending_without_reply").asBoolean(true));
        assertEquals("tg://user?id=51",body.path("entities").get(0).path("url").asString());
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
