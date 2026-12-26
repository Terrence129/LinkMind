package com.linkmind.channel.im;

import com.linkmind.Sha256;
import com.linkmind.channel.im.ImMessageMapper.Row;
import com.linkmind.channel.im.media.ImMedia;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.linkmind.channel.im.ImService.*;

/** Called inside ImService transactions. Payloads are built from admitted fields, never client JSON. */
@Component
final class ImMessages {
    private final ImMapper rooms;
    private final ImMessageMapper db;
    private final ImMedia media;
    private final ObjectMapper json;

    ImMessages(ImMapper rooms, ImMessageMapper db, ImMedia media, ObjectMapper json) {
        this.rooms = rooms;
        this.db = db;
        this.media = media;
        this.json = json;
    }

    private record Body(String text, ImMedia.Descriptor attachment, String url, Double latitude, Double longitude,
                        Person card, String cardKind, List<Message> items, String agentOwner, boolean forwarded) {
        Body(String text, ImMedia.Descriptor attachment, String url, Double latitude, Double longitude,
             Person card, String cardKind, List<Message> items) {
            this(text,attachment,url,latitude,longitude,card,cardKind,items,null,false);
        }
        Body addressedTo(String owner) {
            return new Body(text,attachment,url,latitude,longitude,card,cardKind,items,owner,false);
        }

        static Body plain(String text) { return new Body(text,null,"",null,null,null,null,List.of()); }
        static Body copy(Message source) {
            return new Body(source.text(),source.attachment(),source.url(),source.latitude(),source.longitude(),
                    source.card(),source.cardKind(),source.items(),null,true);
        }

        String search() {
            StringBuilder value = new StringBuilder(text);
            if (attachment!=null) value.append(' ').append(attachment.name());
            if (card!=null) value.append(' ').append(card.username()).append(' ')
                    .append("HUMAN".equals(cardKind) ? card.human().name() : card.agent().name());
            if (!url.isEmpty()) value.append(' ').append(url);
            for (Message message : items) value.append(' ').append(copy(message).search());
            return value.toString();
        }

        String mediaIds() {
            if (attachment!=null) return attachment.id();
            return items.stream().map(Message::attachment).filter(Objects::nonNull)
                    .map(ImMedia.Descriptor::id).distinct().collect(Collectors.joining(","));
        }
    }

    Map<String,Message> latest(String owner, String room) {
        return project(owner,db.latest(owner,room)).stream().collect(Collectors.toMap(Message::roomId,Function.identity()));
    }

    List<Message> history(String owner, String room, Long before, Long after, String q, int limit) {
        if ((before!=null && after!=null) || (before!=null && before<1) || (after!=null && after<0))
            throw bad("无效的消息游标");
        checkLimit(limit);
        String query = text(q,200).strip();
        return project(owner,after==null ? db.older(owner,room,before,query,limit).reversed()
                : db.newer(owner,room,after,query,limit));
    }

    List<Message> search(String owner, boolean saved, String before, String q, int limit) {
        if (before!=null) id(before);
        checkLimit(limit);
        return project(owner,saved ? db.favorites(owner,before,text(q,200).strip(),limit)
                : db.search(owner,before,required(q,200),limit));
    }

    private static void checkLimit(int limit) {
        if (limit<1 || limit>100) throw bad("每页可读 1 至 100 条消息");
    }

    Message one(String owner, String messageId) {
        var rows = db.byIds(owner,messageId);
        if (rows.isEmpty()) throw missing();
        return project(owner,rows).getFirst();
    }

    // A reply is a reference, not a copy. Re-read in one batch to respect recalls and join cursors.
    private List<Message> project(String owner, List<Row> rows) {
        String refs = rows.stream().map(Row::replyId).filter(Objects::nonNull).distinct().collect(Collectors.joining(","));
        var replies = new HashMap<String,Message>();
        if (!refs.isEmpty()) {
            for (Row row : db.byIds(owner,refs)) replies.put(row.id(),project(row,null));
        }
        return rows.stream().map(r -> project(r,replies.get(r.replyId()))).toList();
    }

    private Message project(Row row, Message reply) {
        var sender = json.readValue(row.sender(),Card.class);
        Body body = row.recalledAt()==null ? json.readValue(row.body(),Body.class) : Body.plain("");
        return new Message(row.id(),row.roomId(),row.seq(),row.owner(),row.senderKind(),sender,row.clientId(),
                row.kind(),body.text,body.attachment,body.url,body.latitude,body.longitude,body.card,body.cardKind,
                body.items,reply,row.favorite() && row.recalledAt()==null,row.createdAt(),row.recalledAt(),body.agentOwner,body.forwarded);
    }

    Message send(String owner, String room, String senderKind, Send input) {
        String client = required(input.clientId(),100);
        String hash = Sha256.hex(json.writeValueAsString(input));
        var sent = sent(owner,room,senderKind,client,hash);
        if (!sent.isEmpty()) return sent.getFirst();
        String kind = required(input.kind(),16);
        Body body = admit(owner,room,senderKind,kind,input);
        if (input.agentOwner()!=null) {
            if (!senderKind.equals("HUMAN")) throw denied();
            if (input.agentGrantVersion()==null || input.agentAudienceRevision()==null)
                throw bad("请提供所选助手的授权与收件人版本");
            String agent = id(input.agentOwner());
            if (!rooms.lockAudience(room,agent)) throw stale();
            var current = rooms.activeGrant(room,agent,owner,body.attachment()!=null);
            if (current==null) throw denied();
            if (current.version()!=input.agentGrantVersion() || current.audienceRevision()!=input.agentAudienceRevision())
                throw stale();
            body = body.addressedTo(input.agentOwner());
        } else if (input.agentGrantVersion()!=null || input.agentAudienceRevision()!=null) throw bad("请指定要提醒的助手");
        if (input.replyId()!=null) {
            var parent = one(owner,id(input.replyId()));
            if (!parent.roomId().equals(room) || parent.recalledAt()!=null) throw missing();
        }
        String message = append(owner,room,senderKind,client,0,hash,kind,body,input.replyId());
        rooms.roomChanged(room);
        return one(owner,message);
    }

    void system(String owner, String room, String text) {
        append(owner,room,"HUMAN",UUID.randomUUID().toString(),0,"","SYSTEM",Body.plain(text),null);
    }

    private Body admit(String owner, String room, String senderKind, String kind, Send input) {
        String text = text(input.text(),10000);
        return switch (kind) {
            case "TEXT", "EMOJI" -> {
                if (text.isBlank() || (kind.equals("EMOJI") && text.length()>128)) throw bad("请检查消息内容");
                yield Body.plain(text);
            }
            case "IMAGE", "VIDEO", "VOICE", "FILE" -> {
                var file = senderKind.equals("HUMAN")
                        ? media.requireUpload(owner,id(input.attachmentId()),room,input.epoch())
                        : media.requireOwned(owner,id(input.attachmentId()));
                String expected = switch (kind) {
                    case "IMAGE" -> "image/";
                    case "VIDEO" -> "video/";
                    case "VOICE" -> "audio/";
                    default -> "";
                };
                if (!file.mime().startsWith(expected)) throw bad("附件类型不符，请检查后重试");
                yield new Body(text,file,"",null,null,null,null,List.of());
            }
            case "LINK" -> new Body(text,null,link(input.url()),null,null,null,null,List.of());
            case "LOCATION" -> {
                Double lat = input.latitude(), lon = input.longitude();
                if (lat==null || lon==null || !Double.isFinite(lat) || !Double.isFinite(lon)
                        || Math.abs(lat)>90 || Math.abs(lon)>180) throw bad("位置坐标无效");
                yield new Body(text,null,"",lat,lon,null,null,List.of());
            }
            case "CARD" -> {
                String target = id(input.cardOwner());
                if (!target.equals(owner) && rooms.friends(owner,target)!=1) throw denied();
                var card = rooms.person(target);
                if (card==null) throw missing();
                yield new Body(text,null,"",null,null,json.readValue(card,Person.class),identity(input.cardKind()),List.of());
            }
            default -> throw bad("不支持此消息类型");
        };
    }

    private static String link(String value) {
        try {
            var parsed = URI.create(required(value,2048));
            if (parsed.getHost()!=null && parsed.getUserInfo()==null
                    && ("https".equalsIgnoreCase(parsed.getScheme()) || "http".equalsIgnoreCase(parsed.getScheme())))
                return parsed.toASCIIString();
        } catch (IllegalArgumentException invalid) {
            // A malformed URI is rejected below.
        }
        throw bad("请使用完整的 http 或 https 链接");
    }

    private String append(String owner, String room, String senderKind, String client, int index,
                          String hash, String kind, Body body, String reply) {
        String result = db.append(owner,room,senderKind,client,index,hash,kind,json.writeValueAsString(body),body.search(),reply);
        if (result==null) throw stale();
        String attachments = body.mediaIds();
        if (!attachments.isEmpty()) db.attachments(result,attachments);
        return result;
    }

    List<Message> sent(String owner, String room, String senderKind, String client, String hash) {
        var existing = db.sent(owner,room,senderKind,client);
        if (hash!=null && !existing.isEmpty() && !hash.equals(existing.getFirst().requestHash())) throw stale();
        return project(owner,existing);
    }

    String source(String owner, Forward input) {
        if (input.messageIds()==null || input.messageIds().isEmpty() || input.messageIds().size()>50)
            throw bad("请选择 1 至 50 条消息");
        String source = db.room(owner,id(input.messageIds().getFirst()));
        if (source==null) throw missing();
        return source;
    }

    List<Message> forward(String owner, String source, String room, Forward input) {
        String client = required(input.clientId(),100);
        String hash = Sha256.hex(json.writeValueAsString(input));
        var sent = sent(owner,room,"HUMAN",client,hash);
        if (!sent.isEmpty()) return sent;
        var rows = db.byIds(owner,ids(input.messageIds()));
        if (rows.size()!=input.messageIds().size()) throw missing();
        Map<String,Message> found = new HashMap<>();
        for (Row row : rows) {
            if (!row.roomId().equals(source) || row.recalledAt()!=null || row.kind().equals("SYSTEM")) throw missing();
            if (input.merged() && row.kind().equals("BUNDLE")) throw bad("不能再次合并转发聊天记录");
            found.put(row.id(),project(row,null));
        }
        var selected = input.messageIds().stream().map(found::get).toList();
        if (input.merged()) {
            var items = selected.stream().map(ImMessages::snapshot).toList();
            Body body = new Body("",null,"",null,null,null,null,items,null,true);
            append(owner,room,"HUMAN",client,0,hash,"BUNDLE",body,null);
        } else {
            int index = 0;
            for (var message : selected)
                append(owner,room,"HUMAN",client,index++,hash,message.kind(),Body.copy(message),null);
        }
        rooms.roomChanged(room);
        return sent(owner,room,"HUMAN",client,hash);
    }

    // Deliberately omit source room identifiers, private favorite state and unselected quotes.
    private static Message snapshot(Message m) {
        return new Message(UUID.randomUUID().toString(),"",0,m.owner(),m.senderKind(),m.sender(),"",m.kind(),m.text(),
                m.attachment(),m.url(),m.latitude(),m.longitude(),m.card(),m.cardKind(),List.of(),null,false,m.createdAt(),null,null,true);
    }

    void favorite(String owner, String message, boolean favorite) {
        if (favorite) {
            if (db.save(owner,message)!=1) throw missing();
        } else db.unsave(owner,message);
        rooms.changed(owner);
    }

    void recall(String owner, String message) {
        String room = db.room(owner,message);
        if (room==null) throw missing();
        if (rooms.lock(owner,room)==null) throw missing();
        if (db.recall(owner,message)!=1) throw bad("仅可在两分钟内撤回本人发送的消息");
        rooms.roomChanged(room);
    }
}
