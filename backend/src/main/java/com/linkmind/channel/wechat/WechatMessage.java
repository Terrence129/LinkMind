package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelInbox;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;

record WechatMessage(String thread, String kind, String title, String id, String sender,
                     String text, String quote, OffsetDateTime occurredAt, boolean addressed, String serverId, boolean verifiedSender) implements ChannelInbox.Incoming {
    static boolean liveIncoming(JsonNode event) {
        var data = event.path("data");
        return "message.committed".equals(field(event, "kind"))
                && "incoming".equals(field(data, "direction")) && "live".equals(field(data, "origin"));
    }

    static WechatMessage eligible(String ownUsername, String threadId, String messageId,
                                  JsonNode thread, JsonNode message, boolean observe) {
        boolean addressed=true;
        String kind = field(thread, "kind");
        String sender = field(message, "senderId");
        if (!threadId.equals(field(thread, "id")) || !threadId.equals(field(message, "threadId"))
                || !messageId.equals(field(message, "id")) || !"incoming".equals(field(message, "direction"))
                || sender.isBlank() || sender.equals(ownUsername) || message.path("recall").isObject()) return null;
        if ("direct".equals(kind)) {
            if (!threadId.equals(sender)) return null;
        } else if ("group".equals(kind)) {
            var mentions = message.path("mentions");
            if (!"known".equals(field(mentions, "state")) || !mentions.path("self").isBoolean()
                    || !mentions.path("self").asBoolean()) {
                if (!observe) return null;
                addressed=false;
            }
        } else {
            return null;
        }
        var quote = message.path("quote");
        int type = message.path("type").asInt(0);
        String body = field(message, "body");
        if ((type != 1 && (type != 49 || !quote.isObject())) || !valid(body, 12000)) return null;
        String quotedText = field(quote, "embeddedText");
        String visibleQuote = "embedded".equals(field(quote, "state")) && quote.path("type").asInt(0) == 1
                && valid(quotedText, 4000) && !ChannelInbox.linkCode(quotedText.strip()) ? quotedText : null;
        String title = field(thread, "displayName");
        if (!valid(title, 160)) title = "group".equals(kind) ? "微信群聊" : "微信好友";
        return new WechatMessage(threadId, kind, title, messageId, sender, body, visibleQuote, occurredAt(message), addressed, field(message,"serverId"), false);
    }

    WechatMessage withVerifiedSender() {
        return new WechatMessage(thread,kind,title,id,sender,text,quote,occurredAt,addressed,serverId,true);
    }

    private static OffsetDateTime occurredAt(JsonNode message) {
        try {
            return OffsetDateTime.parse(field(message, "createdAt"));
        } catch (DateTimeParseException unavailable) {
            return null;
        }
    }

    static boolean friend(String sender, JsonNode relation) {
        return sender.equals(field(relation, "id")) && "friend".equals(field(relation, "relation"))
                && relation.path("blocked").isBoolean() && !relation.path("blocked").asBoolean();
    }

    static String field(JsonNode object, String key) {
        JsonNode node = object.path(key);
        return node.isString() ? node.asString() : "";
    }

    static boolean valid(String text, int limit) {
        return text != null && !text.isBlank() && text.length() <= limit && text.indexOf(0) == -1;
    }
}
