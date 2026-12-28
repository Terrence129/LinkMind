package com.linkmind.channel.douyin;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.ChannelArchive;
import com.linkmind.channel.archive.HistoryWindow;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;

/** Ordinary context stays local. Only an authorized owner lookup can request a platform page. */
@Component
record DouyinArchive(DouyinProcess child, ObjectMapper json, com.linkmind.media.MediaReader reader,com.linkmind.channel.ChannelMapper channels) implements ChannelArchive {
    public String application() { return "douyin"; }

    @Override public com.linkmind.channel.ChannelEndpoint.Picture portrait(Connection c,Query q) {
        if (!child.authorised(c.ownerId()) || !child.accepts(c.accountId())) throw new IllegalArgumentException();
        var data=child.call(java.util.Map.of("op","avatar","account",c.accountId(),"identity",c.ownUsername(),
                "thread",q.thread()==null ? "" : q.thread(),"author",q.author()==null ? "" : q.author()));
        if (q.thread()==null && !c.accountId().equals(data.path("author").asString(""))) throw new IllegalArgumentException();
        if (q.author()!=null && !q.author().equals(data.path("author").asString(""))) throw new IllegalArgumentException();
        return DouyinChannel.downloadPortrait(data.path("avatar").asString(""));
    }

    public JsonNode fetch(Connection c, Query q) {
        return fetch(c,q,false);
    }

    public JsonNode fetchForOwner(Connection c, Query q) {
        if (!q.privateAudience()) throw new IllegalArgumentException();
        return fetch(c,q,true);
    }

    private JsonNode fetch(Connection c, Query q, boolean platform) {
        return switch (q.kind()) {
            case PROFILE -> {
                if (!platform || !child.authorised(c.ownerId()) || !child.accepts(c.accountId()))
                    throw new IllegalArgumentException();
                var data=child.call(java.util.Map.of("op","profile","account",c.accountId(),
                        "identity",c.ownUsername(),"thread",q.thread()));
                String uid=data.path("author").asString("");
                if (!uid.matches("[1-9][0-9]{0,39}") || uid.equals(c.accountId()) || uid.equals(c.ownUsername()))
                    throw new IllegalArgumentException();
                var result=json.createObjectNode().put("author",uid);
                for (var field:java.util.List.of("nickname","signature","coverage")) {
                    var value=data.path(field).asString("").strip();
                    if (!value.isEmpty() && value.length()<=1024 && value.indexOf(0)<0 && !ChannelInbox.linkCode(value))
                        result.put(field,value);
                }
                yield result;
            }
            case MESSAGES -> platform
                    ? HistoryWindow.read(json,q,1,(cursor,limit)->page(q,read(c,q,cursor,true)))
                    : HistoryWindow.read(json,q,(cursor,limit)->page(q,read(c,q,cursor,false)));
            case MEDIA -> {
                var anchor=read(c,q,null,false).path("anchor");
                if (!q.message().equals(anchor.path("id").asString("")) || !q.thread().equals(anchor.path("thread").asString(""))
                        || (q.receivedSender()!=null && (!q.receivedSender().equals(anchor.path("sender").asString(""))
                            || anchor.path("outgoing").asBoolean(true)))
                        || DouyinMessage.attachment(anchor)==null || (q.imageOnly() && !"image".equals(anchor.path("media").asString(""))))
                    throw new IllegalArgumentException();
                yield json.createObjectNode().put("threadId",q.thread()).put("id",q.message())
                        .put("kind",DouyinMessage.attachment(anchor).type()).put("fingerprint",anchor.path("mediaRevision").asString(""));
            }
            case MESSAGE -> {
                var data=read(c,q,null,platform);
                var anchor=data.path("anchor");
                if (!q.message().equals(anchor.path("id").asString("")) || !visible(anchor,q))
                    throw new IllegalArgumentException();
                yield render(anchor,q.offset(),4000).put("partial",true).put("coverage",coverage(data));
            }
            default -> throw new IllegalArgumentException();
        };
    }

    public java.util.List<String> inspect(Connection c,Query q,ObjectNode result,boolean vision) {
        if (!vision && "image".equals(result.path("kind").asString(""))) {
            result.put("visual","MODEL_DOES_NOT_SUPPORT_IMAGES");
            return java.util.List.of();
        }
        var revision=result.path("fingerprint").asString();
        var content=child.media(c,q.thread(),q.message(),revision);
        var file=content.file();
        if (!file.type().equals(result.path("kind").asString(""))) throw new IllegalArgumentException();
        String kind=com.linkmind.media.MediaFormat.kind(content.bytes(),file.name(),file.type()+"/");
        if (q.imageOnly() && !com.linkmind.media.MediaReader.IMAGES.contains(kind)) throw new IllegalArgumentException();
        var material=reader.read(c.ownerId(),kind,content.bytes(),q.offset(),vision,true,()->
                channels.permissions(c.ownerId(),c.id()).filter(p->p.mediaRead() && p.version()==c.version()).isPresent()
                        && revision.equals(read(c,q,null,false).path("anchor").path("mediaRevision").asString(null)));
        result.set("contentEvidence",material.evidence());
        return material.images();
    }

    private JsonNode read(Connection c,Query q,String cursor,boolean platform) {
        return child.messages(c,q.thread(),cursor,q.message(),platform,false);
    }

    private String coverage(JsonNode data) {
        return switch (data.path("source").asString("")) {
            case "platform" -> "one read-only platform page, supported messages only";
            case "fallback" -> "platform history unavailable, local cache only";
            default -> "local cache only, up to 500 recent records";
        };
    }

    private ObjectNode page(Query q,JsonNode data) {
        var rows=data.path("messages");
        if (!rows.isArray()) throw new IllegalArgumentException();
        var page=json.createObjectNode().put("partial",true).put("scanned",rows.size())
                .put("coverage",coverage(data)).put("nextCursor",data.path("nextCursor").asString(null));
        var items=page.putArray("items");
        for (var row:rows) if (visible(row,q)) items.add(render(row,0,400));
        return page;
    }

    private boolean visible(JsonNode row,Query q) {
        String kind=q.thread().startsWith("0:1:") ? "direct" : "group";
        if (!q.thread().equals(row.path("thread").asString("")) || !kind.equals(row.path("kind").asString("")))
            throw new IllegalArgumentException();
        String text=row.path("text").asString("");
        if (text.isBlank() || row.path("incomplete").asBoolean(false) || ChannelInbox.linkCode(text.strip())) return false;
        var time=Instant.parse(row.path("createdAt").asString());
        return (q.from()==null || !time.isBefore(q.from())) && (q.until()==null || time.isBefore(q.until()))
                && (q.search()==null || text.contains(q.search()))
                && (q.author()==null || q.author().equals(row.path("sender").asString()));
    }

    private ObjectNode render(JsonNode row,int offset,int limit) {
        String text=row.path("text").asString();
        if (offset>=text.length() || Character.isLowSurrogate(text.charAt(offset))) throw new IllegalArgumentException();
        int end=Math.min(text.length(),offset+limit);
        if (end<text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        var item=json.createObjectNode().put("threadId",row.path("thread").asString())
                .put("id",row.path("id").asString()).put("senderId",row.path("sender").asString())
                .put("direction",row.path("outgoing").asBoolean()?"outgoing":"incoming")
                .put("createdAt",row.path("createdAt").asString()).put("body",text.substring(offset,end));
        var file=DouyinMessage.attachment(row);
        if (file!=null) item.put("media",true).set("attachments",json.valueToTree(java.util.List.of(file)));
        if (row.hasNonNull("senderName")) item.put("senderName",row.get("senderName").asString());
        if (end<text.length()) item.put("truncated",true).put("nextOffset",end);
        return item;
    }
}
