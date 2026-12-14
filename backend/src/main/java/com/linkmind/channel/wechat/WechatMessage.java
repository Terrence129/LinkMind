package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper.Trigger;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.function.Supplier;

record WechatMessage(String thread, String kind, String title, String id, String sender,
                     String text, String quote, OffsetDateTime occurredAt, Trigger trigger, String serverId,
                     boolean verifiedSender, String referenceServerId, boolean mentionsOthers, boolean spoken) implements ChannelInbox.Incoming {
    static boolean liveIncoming(JsonNode event) {
        var data = event.path("data");
        return "message.committed".equals(field(event, "kind"))
                && "incoming".equals(field(data, "direction")) && "live".equals(field(data, "origin"));
    }

    static WechatMessage eligible(String ownUsername, String threadId, String messageId,
                                  JsonNode thread, JsonNode message, boolean observe) {
        return eligible(ownUsername, threadId, messageId, thread, message, observe, ignored -> false, Optional::empty);
    }

    static WechatMessage eligible(String ownUsername, String threadId, String messageId,
                                  JsonNode thread, JsonNode message, boolean observe,
                                  Predicate<String> sentHere, Supplier<Optional<String>> continuation) {
        String kind = field(thread, "kind");
        String sender = field(message, "senderId");
        if (!threadId.equals(field(thread, "id")) || !threadId.equals(field(message, "threadId"))
                || !messageId.equals(field(message, "id")) || !"incoming".equals(field(message, "direction"))
                || sender.isBlank() || sender.equals(ownUsername) || message.path("recall").isObject()) return null;
        var quote = message.path("quote");
        int type = message.path("type").asInt(0);
        String body = field(message, "body");
        if (type==34) body=null;
        else if (type==3 || type==43 || (type==49 && message.path("appMessageType").asInt(0)==6))
            body=switch(type) { case 3 -> "[图片]"; case 43 -> "[视频]"; default -> "[文件]"; };
        else if ((type != 1 && (type != 49 || !quote.isObject())) || !valid(body, 12000)) return null;
        String visibleQuote = quoteText(quote);
        Trigger trigger;
        String reference = null;
        boolean others = false;
        if ("direct".equals(kind)) {
            if (!threadId.equals(sender)) return null;
            trigger = Trigger.DIRECT;
        } else if ("group".equals(kind)) {
            var mentions = message.path("mentions");
            boolean mentioned = "known".equals(field(mentions, "state")) && mentions.path("self").isBoolean()
                    && mentions.path("self").asBoolean();
            others = mentions.path("all").asBoolean(false);
            for (var member : mentions.path("userIds")) {
                if (!ownUsername.equals(member.asString(""))) others = true;
            }
            if (visibleQuote != null && type == 49 && message.path("appMessageType").asInt(0) == 57)
                reference = ownReference(quote,ownUsername,sentHere);
            if (mentioned) trigger = Trigger.MENTION;
            else if (reference != null) trigger = Trigger.QUOTE;
            else {
                var prior = type == 1 && !message.hasNonNull("quote") && !others
                        ? continuation.get().orElse(null) : null;
                if (prior == null && !observe) return null;
                trigger = prior == null ? Trigger.OBSERVE : Trigger.FOLLOW_UP;
                reference = prior;
            }
        } else {
            return null;
        }
        String title = field(thread, "displayName");
        if (!valid(title, 160)) title = "group".equals(kind) ? "微信群聊" : "微信好友";
        return new WechatMessage(threadId, kind, title, messageId, sender, body, visibleQuote, occurredAt(message),
                trigger, field(message,"serverId"), false, reference, others, type==34);
    }

    private static String quoteText(JsonNode quote) {
        int type = quote.path("type").asInt(0);
        if (type!=1 && !(type==49 && quote.path("appMessageType").asInt(0)==57)) return null;
        String text = field(quote,"embeddedText");
        if (!"embedded".equals(field(quote,"state")) || !valid(text,16384) || ChannelInbox.linkCode(text.strip())) return null;
        return text.codePointCount(0,text.length()) <= 4000 ? text : text.substring(0,text.offsetByCodePoints(0,4000));
    }

    // Both sender and direction come from the embedded payload. Only a receipt
    // on this account and in this room establishes our own speech.
    private static String ownReference(JsonNode quote, String ownUsername, Predicate<String> sentHere) {
        if (quote.hasNonNull("senderId") && !ownUsername.equals(field(quote,"senderId"))) return null;
        if (quote.hasNonNull("direction") && !"outgoing".equals(field(quote,"direction"))) return null;
        String server = field(quote,"serverId");
        return valid(server,512) && sentHere.test(server) ? server : null;
    }

    WechatMessage withVerifiedSender() {
        return new WechatMessage(thread,kind,title,id,sender,text,quote,occurredAt,trigger,serverId,true,
                referenceServerId,mentionsOthers,spoken);
    }

    WechatMessage transcript(String value) {
        if (!spoken || !valid(value,20000)) throw new IllegalArgumentException();
        return new WechatMessage(thread,kind,title,id,sender,value,quote,occurredAt,trigger,serverId,
                verifiedSender,referenceServerId,mentionsOthers,true);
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
