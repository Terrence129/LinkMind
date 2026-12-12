package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.archive.HistoryWindow;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.archive.ChannelArchive;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.wechat.WechatMessage.field;

@Component
final class WechatArchive implements ChannelArchive {
    private final WechatClient client;
    private final ObjectMapper json;
    private final String owner;
    private final String account;

    WechatArchive(WechatClient client, ObjectMapper json, @Value("${linkmind.wechat.owner}") String owner,
                  @Value("${linkmind.wechat.account}") String account) {
        this.client=client;
        this.json=json;
        this.owner=owner;
        this.account=account;
    }

    public String application() { return "wechat"; }

    void verify(ChannelMapper.Connection connection) {
        if (!client.configured() || !connection.ownerId().equals(owner)
                || (!account.isBlank() && !connection.accountId().equals(account))) throw new IllegalArgumentException();
        var status=client.read(connection.accountId(),"");
        if (!field(status,"id").equals(connection.accountId()) || !field(status,"ownUsername").equals(connection.ownUsername())
                || !status.path("authenticated").asBoolean(false)) throw new IllegalArgumentException();
    }

    @Override public JsonNode fetch(ChannelMapper.Connection connection, Query q) {
        verify(connection);
        String id=connection.accountId();
        var result=switch (q.kind()) {
            case STICKERS -> stickers(id,q.offset());
            case THREADS -> page(id,q,"/threads");
            case CONTACTS -> page(id,q,"/contacts");
            case MEMBERS -> page(id,q,"/groups/"+segment(q.thread())+"/members");
            case MESSAGES -> {
                String path=q.thread()==null ? "/messages" : "/threads/"+segment(q.thread())+"/messages";
                boolean filtered=q.from()!=null || q.until()!=null || q.author()!=null || q.search()!=null;
                yield filtered ? HistoryWindow.read(json,q,(cursor,limit) -> page(id,q,path,cursor,limit))
                               : page(id,q,path);
            }
            case MESSAGE,ARTICLE,MEDIA -> detail(id,q);
        };
        verify(connection);
        return result;
    }

    private ObjectNode stickers(String account,int offset) {
        var rows=client.read(account,"/custom-stickers").path("items");
        if (!rows.isArray()) throw new IllegalArgumentException();
        var result=json.createObjectNode();
        var items=result.putArray("items");
        for (int i=offset;i<Math.min(offset+20,rows.size());i++) items.add(fields(rows.get(i),"id","caption"));
        if (offset+20<rows.size()) result.put("nextOffset",offset+20);
        return result;
    }

    private ObjectNode page(String account,Query q,String path) {
        return page(account,q,path,q.cursor(),20);
    }

    private ObjectNode page(String account, Query q, String path, String cursor, int limit) {
        String url=path+"?limit="+limit+(q.search()==null ? "" : "&search="+segment(q.search()))
                +(cursor==null ? "" : "&cursor="+segment(cursor));
        var data=client.read(account,url);
        if (!data.path("items").isArray() || !data.has("nextCursor")
                || (data.hasNonNull("nextCursor") && (!data.get("nextCursor").isString()
                    || field(data,"nextCursor").isBlank() || field(data,"nextCursor").equals(cursor))))
            throw new IllegalArgumentException();
        var out=json.createObjectNode();
        if (data.hasNonNull("asOfEventCursor")) out.set("asOfEventCursor",data.get("asOfEventCursor"));
        out.put("partial",data.path("coverage").path("partial").asBoolean(true));
        if (data.path("coverage").path("databases").isArray()) {
            var databases=out.putArray("databases");
            for (var db:data.path("coverage").path("databases"))
                databases.add(fields(db,"kind","state","reason"));
        }
        out.set("nextCursor",data.path("nextCursor").isString() ? data.get("nextCursor") : json.nullNode());
        out.put("more",data.path("nextCursor").isString());
        var items=out.putArray("items");
        java.time.Instant previous=null;
        boolean ordered=true;
        out.put("scanned",data.path("items").size());
        for (var row:data.path("items")) {
            if (row.hasNonNull("accountId") && !account.equals(field(row,"accountId"))) throw new IllegalArgumentException();
            if (q.kind()==Kind.MESSAGES) {
                if (field(row,"threadId").isBlank() || field(row,"id").isBlank()) {
                    out.put("partial",true);
                    continue;
                }
                if (q.thread()!=null && !q.thread().equals(field(row,"threadId"))) throw new IllegalArgumentException();
                if (q.from()!=null || q.until()!=null) {
                    try {
                        var time=java.time.OffsetDateTime.parse(field(row,"createdAt")).toInstant();
                        if (previous!=null && time.isAfter(previous)) {
                            ordered=false;
                            out.put("partial",true);
                        }
                        previous=time;
                        if ((q.from()!=null && time.isBefore(q.from())) || (q.until()!=null && !time.isBefore(q.until()))) continue;
                    } catch (java.time.DateTimeException absent) {
                        out.put("partial",true);
                        continue;
                    }
                }
                if (q.author()!=null && !q.author().equals(field(row,"senderId"))) {
                    if (field(row,"senderId").isBlank()) out.put("partial",true);
                    continue;
                }
                items.add(message(row,false));
            } else if (q.kind()==Kind.MEMBERS && !q.privateAudience()) {
                items.add(fields(row,"id","roomDisplayName","mentionName"));
            } else {
                items.add(fields(row,"id","kind","displayName","name","roomDisplayName","mentionName","username",
                        "nickname","alias","relation","unreadCount","readStateVersion","blocked","folded","isInGroup"));
            }
        }
        if (ordered && previous!=null && q.from()!=null && previous.isBefore(q.from()))
            out.put("beforeWindow",true);
        return out;
    }

    private ObjectNode detail(String account, Query q) {
        var path="/messages/"+segment(q.message());
        var row=client.read(account,path);
        if (!q.message().equals(field(row,"id")) || !q.thread().equals(field(row,"threadId"))
                || (row.hasNonNull("accountId") && !account.equals(field(row,"accountId"))))
            throw new IllegalArgumentException();
        var out=message(row,true);
        if (out.path("unavailable").asBoolean(false)) return out;
        if (q.kind()==Kind.MEDIA) {
            var media=client.read(account,path+"/media");
            var assets=out.putArray("assets");
            if (!media.path("items").isArray()) throw new IllegalArgumentException();
            for (var asset:media.path("items")) {
                if (!account.equals(field(asset,"accountId")) || !q.message().equals(field(asset,"messageId")))
                    throw new IllegalArgumentException();
                var preview=fields(asset,"id","filename","kind","contentType","state","byteLength","actualVariant","reason","sha256");
                if (field(asset,"contentType").startsWith("text/") && "available".equals(field(asset,"state"))
                        && !field(asset,"id").isBlank()) {
                    var text=client.textAsset(account,field(asset,"id"),q.offset());
                    if (!ChannelInbox.linkCode(text.strip())) preview.put("text",text);
                    if (text.length()>=4095) out.put("nextOffset",q.offset()+text.length());
                }
                assets.add(preview);
            }
            out.remove("chatHistory");
            out.remove("body");
            return out;
        } else if (q.kind()==Kind.ARTICLE) {
            out.put("article",field(client.read(account,path+"/article"),"markdown"));
        }
        // Large single-message details (including nested forwards) remain addressable in chunks.
        String value=json.writeValueAsString(out);
        if (value.length()<=8000 && q.offset()==0) return out;
        int start=Math.min(q.offset(),value.length());
        int end=Math.min(value.length(),start+8000);
        if (end<value.length() && Character.isLowSurrogate(value.charAt(end))) end--;
        var chunk=fields(row,"id","threadId","version","senderId","serverId","createdAt");
        chunk.put("fingerprint",fingerprint(row));
        chunk.put("fragment",value.substring(start,end));
        if (end<value.length()) chunk.put("nextOffset",end);
        return chunk;
    }

    private ObjectNode message(JsonNode row,boolean full) {
        var out=fields(row,"id","threadId","senderId","serverId","direction","createdAt","type","appMessageType");
        // Pairing credentials and recalled content may never enter history tools.
        if (row.hasNonNull("recall") || ChannelInbox.linkCode(field(row,"body").strip())) return out.put("unavailable",true);
        out.put("fingerprint",fingerprint(row));
        String body=field(row,"body");
        int end=Math.min(body.length(),720);
        if (end<body.length() && Character.isLowSurrogate(body.charAt(end))) end--;
        out.put("body",full ? body : body.substring(0,end));
        if (!full && body.length()>end) out.put("truncated",true);
        if (full) {
            for (String key:List.of("summary","mentions","quote","link","media","chatHistory","location","card","file","voice","transcript","sticker"))
                if (row.hasNonNull(key) && !credential(row.get(key))) out.set(key,row.get(key));
        } else {
            for (String key:List.of("quote","media","chatHistory","link"))
                if (row.hasNonNull(key) && !row.path(key).isEmpty()) out.put(key,true);
        }
        return out;
    }

    // NativeMessage.version changes on unrelated profile writes. Bind only the actual message content.
    static String fingerprint(JsonNode row) {
        try {
            var hash=java.security.MessageDigest.getInstance("SHA-256");
            for (String field:List.of("threadId","id","senderId","serverId","type","direction","body","quote","link",
                    "location","chatHistory","summary","mentions","recall")) {
                if (row.hasNonNull(field)) hash.update(row.get(field).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                hash.update((byte)0);
            }
            return java.util.HexFormat.of().formatHex(hash.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean credential(JsonNode node) {
        if (node.isString()) return ChannelInbox.linkCode(node.asString().strip());
        for (var child:node) if (credential(child)) return true;
        return false;
    }

    private ObjectNode fields(JsonNode source,String... names) {
        var out=json.createObjectNode();
        for (String key:names) if (source.hasNonNull(key)) out.set(key,source.get(key));
        return out;
    }
}
