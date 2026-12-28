package com.linkmind.channel.wechat;

import com.linkmind.media.MediaReader;
import com.linkmind.media.MediaFormat;
import com.linkmind.channel.ChannelEndpoint.Attachment;
import com.linkmind.channel.ChannelEndpoint.Content;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelEndpoint;
import com.linkmind.channel.ChannelEndpoint.Incoming;
import com.linkmind.channel.ChannelEndpoint.Message;
import com.linkmind.channel.ChannelEndpoint.Page;
import com.linkmind.channel.ChannelEndpoint.Preview;
import com.linkmind.channel.archive.HistoryWindow;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.archive.ChannelArchive;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.wechat.WechatMessage.field;

@Component
final class WechatArchive implements ChannelArchive, ChannelEndpoint.Reader {
    private final WechatClient client;
    private final WechatAudio audio;
    private final ObjectMapper json;
    private final MediaReader reader;

    WechatArchive(WechatClient client,WechatAudio audio,ObjectMapper json,MediaReader reader) {
        this.reader=reader;
        this.client=client;
        this.audio=audio;
        this.json=json;
    }

    public String application() { return "wechat"; }

    void verify(ChannelMapper.Connection connection) {
        if (!client.configured() || !connection.ownerId().equals(client.owner())
                || !connection.accountId().equals(client.account())) throw new IllegalArgumentException();
        var status=client.read(connection.accountId(),"");
        if (!field(status,"id").equals(connection.accountId()) || !field(status,"ownUsername").equals(connection.ownUsername())
                || !status.path("authenticated").asBoolean(false)) throw new IllegalArgumentException();
    }

    @Override public ChannelEndpoint.Picture portrait(ChannelMapper.Connection account, Query q) {
        verify(account);
        String subject=account.ownUsername(), room=null;
        if (q.author()!=null) {
            room=q.thread();
            subject=q.author();
            verifyMember(account.accountId(),room,subject);
        } else if (q.thread()!=null) {
            subject=q.thread();
            contact(account.accountId(),subject);
        }
        var image=client.portrait(account.accountId(),subject,room);
        verify(account);
        return image;
    }

    @Override public ChannelEndpoint.Picture avatar(ChannelMapper.Connection account, String subject) {
        verify(account);
        var image = client.avatar(account.accountId(), subject);
        verify(account);
        return image;
    }

    @Override public ChannelEndpoint.Picture sticker(ChannelMapper.Connection account, ChannelMapper.Thread thread, String message) {
        verify(account);
        String id = account.accountId();
        var original = original(id, thread.threadId(), message);
        if (original.path("type").asInt(0) != 47) throw new IllegalArgumentException();
        var media = client.read(id, "/messages/" + segment(message) + "/media");
        for (var asset : media.path("items")) {
            if (!id.equals(field(asset, "accountId")) || !message.equals(field(asset, "messageId")))
                throw new IllegalArgumentException();
            if (!"available".equals(field(asset, "state")) || !"sticker".equals(field(asset, "kind"))
                    || !WechatMessage.valid(field(asset, "id"), 8192)) continue;
            var image = client.sticker(id, field(asset, "id"));
            verify(account);
            if (!fingerprint(original).equals(fingerprint(original(id, thread.threadId(), message))))
                throw new IllegalArgumentException();
            return image;
        }
        throw new IllegalArgumentException();
    }

    JsonNode original(String account, String thread, String message) {
        if (!WechatMessage.valid(message, 8192)) throw new IllegalArgumentException();
        var row = client.read(account, "/messages/" + segment(message));
        checkAccount(row, account);
        if (!message.equals(field(row, "id")) || !thread.equals(field(row, "threadId")) || !usable(row))
            throw new IllegalArgumentException();
        return row;
    }

    record VoiceInfo(int seconds, String transcript) {}

    // Local playback uses the bridge's WAV only. Never trigger cloud recognition while browsing.
    Object voice(ChannelMapper.Connection c, String thread, String message, String revision, boolean info) {
        if (!audio.readable(c)) throw ChannelInbox.missing();
        verify(c);
        String account = c.accountId();
        var row = original(account, thread, message);
        if (!actions(row).contains("voice") || !fingerprint(row).equals(revision)) throw ChannelInbox.missing();
        var clip = audio.read(account, message);
        if (clip == null) throw ChannelInbox.missing();
        var wave = com.linkmind.voice.Wave.read(clip.data());
        String transcript = info && "incoming".equals(field(row,"direction")) ?
                audio.arrivals().source(c.ownerId(), c.id(), thread, message)
                        .filter(s -> field(row,"serverId").equals(s.server()) && clip.digest().equals(s.digest()))
                        .map(com.linkmind.channel.ChannelAudio.Source::transcript)
                        .filter(t -> !ChannelInbox.linkCode(t.strip())).orElse(null) : null;
        verify(c);
        if (!revision.equals(fingerprint(original(account, thread, message))) || !audio.readable(c))
            throw ChannelInbox.missing();
        return info ? new VoiceInfo(Math.max(1, (int)Math.round(wave.seconds())), transcript) : wave.bytes();
    }

    static boolean usable(JsonNode row) {
        return !row.hasNonNull("recall") && !credential(row.path("body")) && !credential(row.path("quote"))
                && !"recalled".equals(field(row.path("quote"), "state"));
    }

    @Override public ChannelEndpoint.Directory previews(ChannelMapper.Connection account, Set<String> threads) {
        verify(account);
        // One recent-thread page, never a history request per friend in the directory.
        var rows = readPage(account.accountId(), "/threads?limit=200", null);
        var result = new HashMap<String, Preview>();
        for (var row : rows.path("items")) {
            var last = row.path("lastMessage");
            String body = last.isObject() ? displayText(last, "text") : "";
            String title = name(row, "displayName");
            var members = new LinkedHashMap<String, ChannelEndpoint.Face>();
            if ("group".equals(field(row, "kind"))) {
                for (var member : row.path("avatarMembers")) {
                    String id = field(member, "id");
                    if (WechatMessage.valid(id, 1024)) members.putIfAbsent(id, new ChannelEndpoint.Face(name(member, "displayName"), id));
                    if (members.size() == 4) break;
                }
                if (title.isBlank() && field(row, "id").endsWith("@chatroom")) {
                    title = String.join("、", members.values().stream().filter(f -> !f.avatar().equals(account.ownUsername()))
                            .map(ChannelEndpoint.Face::name).filter(n -> !n.isBlank()).limit(3).toList());
                }
                String by = senderName(last);
                if (!by.isBlank() && !body.isBlank()) body = by + " · " + body;
            }
            result.put(field(row, "id"), new Preview(body, field(last, "createdAt"), title, List.copyOf(members.values())));
        }
        String ownName = "";
        try {
            var self = client.read(account.accountId(), "/contacts/" + segment(account.ownUsername()));
            checkAccount(self, account.accountId());
            if (account.ownUsername().equals(field(self, "id"))) ownName = name(self, "nickname", "displayName");
        } catch (WechatClient.Unavailable ignored) { /* The local profile may have no self contact. */ }
        Incoming incoming;
        try {
            incoming = incoming(account, threads, field(rows, "sourceGeneration"));
        } catch (RuntimeException unavailable) {
            incoming = null;
        }
        verify(account);
        return new ChannelEndpoint.Directory(new ChannelEndpoint.Face(ownName, account.ownUsername()), result, incoming);
    }

    // One local profile, IDs only. Resume large histories over successive inbox polls.
    private record Profile(UUID connection, String account, String username, Set<String> threads, String generation) {}
    private record Snapshot(Profile profile, Incoming incoming, String cursor, boolean partialCoverage) {}
    private Snapshot snapshot;

    private synchronized Incoming incoming(ChannelMapper.Connection account, Set<String> threads, String generation) {
        if (threads.isEmpty()) return new Incoming(Map.of(), false);
        var profile = new Profile(account.id(), account.accountId(), account.ownUsername(), threads, generation);
        var ids = new HashMap<String, Set<String>>();
        String cursor = null;
        boolean partial = false;
        if (!generation.isBlank() && snapshot != null && snapshot.profile().equals(profile)) {
            if (snapshot.cursor() == null) return snapshot.incoming();
            cursor = snapshot.cursor();
            partial = snapshot.partialCoverage();
            snapshot.incoming().ids().forEach((thread, known) -> ids.put(thread, new HashSet<>(known)));
        }
        snapshot = null;
        for (int page = 0; page < 4; page++) {
            var data = readPage(account.accountId(), "/messages?limit=200" +
                    (cursor == null ? "" : "&cursor=" + segment(cursor)), cursor);
            if (!generation.isBlank() && !generation.equals(field(data, "sourceGeneration"))) {
                throw new IllegalArgumentException("WeChat history changed during the scan");
            }
            partial |= data.path("coverage").path("partial").asBoolean(true);
            for (var row : data.path("items")) {
                String thread = field(row, "threadId");
                String sender = field(row, "senderId");
                int type = row.path("type").asInt(0);
                if (!threads.contains(thread) || !"incoming".equals(field(row, "direction"))
                        || sender.isBlank() || sender.equals(account.ownUsername()) || row.hasNonNull("recall")
                        || type == 10000 || type == 10002 || ChannelInbox.linkCode(field(row, "body").strip())) continue;
                String id = field(row, "id");
                if (WechatMessage.valid(id, 1024)) ids.computeIfAbsent(thread, ignored -> new HashSet<>()).add(id);
                else partial = true;
            }
            cursor = data.hasNonNull("nextCursor") ? field(data, "nextCursor") : null;
            if (cursor == null) break;
        }
        var result = new Incoming(ids, partial || cursor != null);
        if (!generation.isBlank() && (!partial || cursor != null)) snapshot = new Snapshot(profile, result, cursor, partial);
        return result;
    }

    @Override public Page messages(ChannelMapper.Connection account, ChannelMapper.Thread selected, String cursor, String anchor) {
        verify(account);
        String thread = selected.threadId();
        String path = "/threads/" + segment(thread) + "/messages?limit=50";
        var data = readPage(account.accountId(), path + (cursor == null ? "" : "&cursor=" + segment(cursor)), cursor);
        var names = "group".equals(selected.kind()) ? memberNames(account, thread,false) : Map.<String, String>of();
        var messages = new ArrayList<Message>();
        for (var row : data.path("items")) messages.add(displayMessage(row, thread, names));
        Message focused = null;
        if (anchor != null && messages.stream().noneMatch(m -> anchor.equals(m.id()))) {
            try {
                var row = client.read(account.accountId(), "/messages/" + segment(anchor));
                checkAccount(row, account.accountId());
                if (!anchor.equals(field(row, "id"))) throw new IllegalArgumentException();
                focused = displayMessage(row, thread, names);
            } catch (WechatClient.Unavailable e) {
                if (e.status != 404) throw e;
            }
        }
        verify(account);
        return new Page(messages, data.hasNonNull("nextCursor") ? field(data, "nextCursor") : null,
                data.path("coverage").path("partial").asBoolean(true), focused);
    }

    // NativeMessage usually carries only senderId. Resolve the active room once, including paged and pinned messages.
    private record Roster(String account,String username,String room,java.time.Instant until,
                          Map<String,String> names,Map<String,String> publicNames) {}
    private volatile Roster roster;

    @Override public java.util.function.Function<String,String> contactIds(ChannelMapper.Connection account) {
        return java.util.function.Function.identity();
    }

    @Override public Map<String,String> memberLabels(ChannelMapper.Connection account,String room) {
        verify(account);
        var labels=memberNames(account,room,false);
        verify(account);
        return labels;
    }

    Map<String, String> memberNames(ChannelMapper.Connection account, String room,boolean publicOnly) {
        var saved = roster;
        if (saved != null && saved.account().equals(account.accountId()) && saved.username().equals(account.ownUsername())
                && saved.room().equals(room) && java.time.Instant.now().isBefore(saved.until()))
            return publicOnly ? saved.publicNames() : saved.names();
        var result = new HashMap<String, String>();
        var visible = new HashMap<String, String>();
        var cursors = new HashSet<String>();
        String cursor = null;
        try {
            do {
                String path = "/groups/" + segment(room) + "/members?limit=200";
                var page = readPage(account.accountId(), path + (cursor == null ? "" : "&cursor=" + segment(cursor)), cursor);
                if (page.hasNonNull("groupId") && !room.equals(field(page, "groupId"))) return Map.of();
                for (var member : page.path("items")) {
                    String id = field(member, "id");
                    if (!WechatMessage.valid(id, 1024) || (member.hasNonNull("username") && !id.equals(field(member, "username")))) continue;
                    String name = name(member, "displayName", "roomDisplayName", "nickname", "mentionName");
                    if (!name.isBlank()) result.put(id, name);
                    String label=name(member,"mentionName","roomDisplayName","nickname");
                    if (!label.isBlank()) visible.put(id,label);
                }
                cursor = field(page, "nextCursor");
            } while (!cursor.isBlank() && cursors.add(cursor) && cursors.size() < 5);
        } catch (WechatClient.Unavailable | IllegalArgumentException ignored) {
            // Names are optional. Never discard readable history or borrow another group's member list.
            return publicOnly ? visible : result;
        }
        roster = new Roster(account.accountId(), account.ownUsername(), room, java.time.Instant.now().plusSeconds(60),
                Map.copyOf(result),Map.copyOf(visible));
        return publicOnly ? visible : result;
    }

    static String name(JsonNode row, String... keys) {
        for (String key : keys) {
            String value = field(row, key).strip();
            if (WechatMessage.valid(value, 160) && !value.equals(field(row, "id")) && !value.startsWith("wxid_")
                    && !value.endsWith("@chatroom")) return value;
        }
        return "";
    }

    private static String senderName(JsonNode row) {
        String value = name(row, "senderName");
        return value.equals(field(row, "senderId")) ? "" : value;
    }

    private static Message displayMessage(JsonNode row, String thread, Map<String, String> names) {
        if (!thread.equals(field(row, "threadId")) || field(row, "id").isBlank()) throw new IllegalArgumentException();
        String sender = field(row, "senderId");
        boolean hidden = row.hasNonNull("recall") || credential(row.path("body"));
        var quote = hidden ? null : quote(row.path("quote"), names);
        var actions = hidden ? Set.<String>of() : actions(row);
        return new Message(field(row, "id"), field(row, "serverId"), names.getOrDefault(sender, senderName(row)), sender,
                field(row, "direction"), field(row, "createdAt"), displayText(row, "body"), quote,
                !hidden && row.path("type").asInt(0) == 47, actions, actions.isEmpty() ? null : fingerprint(row),null,
                actions.contains("attachment")?List.of(attachment(row)):List.of());
    }

    private static String assetKind(JsonNode row) {
        return switch(row.path("type").asInt(0)) {
            case 3 -> "image";
            case 43 -> "video";
            case 49 -> row.path("appMessageType").asInt(0)==6?"file":"";
            default -> "";
        };
    }

    private static Attachment attachment(JsonNode row) {
        var file=row.path("file");
        String kind=assetKind(row);
        String name=file.path("name").asString(field(file,"filename"));
        if (name.isBlank() && "file".equals(kind)) name=field(row,"body");
        return Attachment.of("file".equals(kind)?MediaFormat.kind(name,field(file,"contentType")):kind,name);
    }

    public Content attachment(ChannelMapper.Connection c,ChannelMapper.Thread thread,String message,String revision,int index,boolean preview) {
        verify(c);
        String account=c.accountId();
        var row=original(account,thread.threadId(),message);
        if (index!=0 || !actions(row).contains("attachment") || !fingerprint(row).equals(revision)) throw ChannelInbox.missing();
        String kind=assetKind(row);
        for (var asset:client.read(account,"/messages/"+segment(message)+"/media").path("items")) {
            if (!account.equals(field(asset,"accountId")) || !message.equals(field(asset,"messageId"))
                    || !kind.equals(field(asset,"kind")) || !"available".equals(field(asset,"state"))
                    || !WechatMessage.valid(field(asset,"id"),8192)) continue;
            byte[] bytes=client.attachment(account,asset);
            if (preview) bytes=reader.worker().playable(bytes);
            verify(c);
            if (!revision.equals(fingerprint(original(account,thread.threadId(),message)))) break;
            return new Content(Attachment.of(kind,field(asset,"filename")),bytes);
        }
        throw ChannelInbox.missing();
    }

    private static ChannelEndpoint.Quote quote(JsonNode quoted, Map<String, String> names) {
        if (!quoted.isObject()) return null;
        String text = switch (field(quoted, "state")) {
            case "recalled" -> "消息已撤回";
            case "embedded" -> displayText(quoted, "embeddedText");
            default -> "原消息不可用";
        };
        String sender = names.getOrDefault(field(quoted, "senderId"), senderName(quoted));
        return new ChannelEndpoint.Quote(field(quoted, "serverId"), sender, field(quoted, "direction"), text);
    }

    static Set<String> actions(JsonNode row) {
        int type = row.path("type").asInt(0);
        int app = row.path("appMessageType").asInt(row.hasNonNull("quote") ? 57 : 0);
        var actions = new HashSet<String>();
        if (!field(row, "body").isBlank() && type != 47 && type != 3) actions.add("copy");
        if (!usable(row) || !Set.of("incoming", "outgoing").contains(field(row, "direction"))) return actions;
        if (type==34) actions.add("voice");
        if (type==3) actions.add("preview");
        if (!assetKind(row).isEmpty()) actions.add("attachment");
        boolean text = type == 1 && !field(row, "body").isBlank();
        boolean link = type == 49 && app == 5;
        boolean common = text || link || type == 3 || type == 43 || type == 48;
        boolean forward = common || type == 47 || (type == 49 && Set.of(1, 3, 4, 6, 8, 19, 51, 57, 87).contains(app));
        if (forward) actions.add("forward");
        if (field(row, "serverId").matches("[1-9][0-9]{0,19}")) {
            if (common) actions.add("favorite");
            if ((forward || type == 34) && !field(row, "senderId").isBlank()) actions.add("reply");
        }
        return actions;
    }

    private static String displayText(JsonNode row, String key) {
        String text = field(row, key);
        if (row.hasNonNull("recall")) return "消息已撤回";
        if (ChannelInbox.linkCode(text.strip())) return "配对码已隐藏";
        if (row.path("type").asInt(0)==3) return "[图片]";
        if (!text.isBlank()) return text;
        return switch (row.path("type").asInt(0)) {
            case 34 -> "[语音]";
            case 43 -> "[视频]";
            case 47 -> "[表情包]";
            case 48 -> "[位置]";
            case 49 -> row.path("appMessageType").asInt(0) == 6 ? "[文件]" : "[分享消息]";
            default -> "[暂不支持的消息]";
        };
    }

    @Override public JsonNode fetch(ChannelMapper.Connection connection, Query q) {
        verify(connection);
        String id=connection.accountId();
        var result=switch (q.kind()) {
            case AVATAR -> throw new IllegalArgumentException();
            case PROFILE,POSTS,POST_IMAGE -> social(connection,q);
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
            case MESSAGE,ARTICLE,MEDIA -> detail(connection,q);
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

    private JsonNode contact(String account,String thread) {
        var contact=client.read(account,"/contacts/"+segment(thread));
        checkAccount(contact,account);
        if (!WechatMessage.friend(thread,contact)) throw new IllegalArgumentException();
        return contact;
    }

    private void verifyMember(String account,String room,String subject) {
        var lookup=client.read(account,"/groups/"+segment(room)+"/members/"+segment(subject));
        checkAccount(lookup,account);
        if (!WechatDispatch.present(lookup,room,subject)) throw new IllegalArgumentException();
    }

    private ObjectNode social(ChannelMapper.Connection c,Query q) {
        String account=c.accountId();
        if (!q.privateAudience() || q.thread()==null) throw new IllegalArgumentException();
        if (q.kind()==Kind.PROFILE) {
            var profile=fields(contact(account,q.thread()),"nickname","alias","signature");
            if (credential(profile)) throw new IllegalArgumentException();
            return profile.put("author",q.thread()).put("coverage","saved contact, may be outdated");
        }
        String author=q.author()==null ? q.thread() : q.author();
        if (q.author()!=null) verifyMember(account,q.thread(),author);
        else if (!c.ownUsername().equals(author)) contact(account,author);
        if (q.kind()==Kind.POST_IMAGE) return post(account,q);
        if (q.cursor()!=null && !postId(q.cursor())) throw new IllegalArgumentException();
        var data=client.read(account,"/moments?author="+segment(author)+"&limit=10&refresh=true"
                +(q.cursor()==null?"":"&before="+q.cursor()));
        checkAccount(data,account);
        if (!data.path("items").isArray() || data.path("items").size()>10) throw new IllegalArgumentException();
        var result=json.createObjectNode().put("partial",true).put("coverage","visible album text only");
        var posts=result.putArray("items");
        for (var row:data.path("items")) {
            checkAccount(row,account);
            if (!author.equals(field(row,"author")) || !postId(field(row,"id"))
                    || row.path("deleted").asBoolean(true)) continue;
            posts.add(summary(row));
        }
        String next=field(data,"next");
        if (postId(next) && !next.equals(q.cursor())) result.put("nextCursor",next);
        return result;
    }

    private static boolean postId(String id) {
        return id!=null && !id.isEmpty() && id.length()<=20 && id.chars().allMatch(c->c>='0' && c<='9');
    }

    private ObjectNode summary(JsonNode row) {
        var item=fields(row,"author","id","createdAt","kind","text");
        if (credential(item)) item.remove("text");
        return item.put("mediaCount",row.path("media").size());
    }

    private ObjectNode post(String account,Query q) {
        if (!postId(q.message())) throw new IllegalArgumentException();
        var row=client.read(account,"/moments/"+q.message()+"?refresh=true");
        checkAccount(row,account);
        if (!(q.author()==null ? q.thread() : q.author()).equals(field(row,"author")) || !q.message().equals(field(row,"id"))
                || row.path("deleted").asBoolean(true) || !"images".equals(field(row,"kind"))
                || q.offset()<0 || q.offset()>=row.path("media").size()) throw new IllegalArgumentException();
        return summary(row);
    }

    private static void checkAccount(JsonNode row, String account) {
        if (row.hasNonNull("accountId") && !account.equals(field(row,"accountId"))) throw new IllegalArgumentException();
    }

    private JsonNode readPage(String account, String url, String cursor) {
        var data=client.read(account,url);
        if (!data.path("items").isArray() || !data.has("nextCursor")
                || (data.hasNonNull("nextCursor") && (!data.get("nextCursor").isString()
                    || field(data,"nextCursor").isBlank() || field(data,"nextCursor").equals(cursor))))
            throw new IllegalArgumentException();
        for (var row : data.path("items")) checkAccount(row, account);
        return data;
    }

    private ObjectNode page(String account, Query q, String path, String cursor, int limit) {
        String url=path+"?limit="+limit+(q.search()==null ? "" : "&search="+segment(q.search()))
                +(cursor==null ? "" : "&cursor="+segment(cursor));
        var data=readPage(account,url,cursor);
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

    @Override
    public Optional<MediaReader.Result> quotedMedia(ChannelMapper.Connection c, Query current,
                                                     JsonNode background, boolean vision) {
        verify(c);
        var row=original(c.accountId(),current.thread(),current.message());
        var quote=row.path("quote");
        String kind=WechatMessage.mediaKind(quote);
        if (kind==null || row.path("appMessageType").asInt(0)!=57
                || !field(background,"quote").equals(WechatMessage.quoteText(quote))) return Optional.empty();
        String server=field(quote,"serverId");
        String source=null;
        for (var line:background.path("recent")) {
            if (!line.path("quoted").asBoolean(false) || !current.thread().equals(field(line,"threadId"))) continue;
            if (source!=null || server.isBlank()) throw new IllegalArgumentException();
            source=field(line,"id");
        }
        boolean embedded=quote.path("type").asInt(0)==3 && quote.path("embeddedImage").asBoolean(false);
        if (source==null && !embedded) return Optional.empty();
        var query=source==null ? current : new Query(Kind.MEDIA,current.thread(),null,null,source,0,null,null,null,current.privateAudience());
        var data=detail(c,query);
        if (data.has("unavailable") || (source!=null && (!server.equals(field(data,"serverId"))
                || !kind.equals(WechatMessage.mediaKind(data))))) throw new IllegalArgumentException();
        if (embedded && source!=null && !hasAvailableImage(data)) {
            query=current;
            data=detail(c,current);
        }
        var images=inspect(c,query,data,vision);
        var evidence=json.createObjectNode();
        for (String key:List.of("contentEvidence","transcript","visual"))
            if (data.has(key)) evidence.set(key,data.get(key));
        for (var asset:data.path("assets")) {
            if (asset.has("text")) { evidence.set("text",asset.get("text")); break; }
        }
        if (evidence.isEmpty()) return Optional.empty();
        verify(c);
        if (!fingerprint(row).equals(fingerprint(original(c.accountId(),current.thread(),current.message()))))
            throw new IllegalArgumentException();
        return Optional.of(new MediaReader.Result(evidence,images));
    }

    private static boolean hasAvailableImage(JsonNode data) {
        for (var asset:data.path("assets"))
            if ("available".equals(field(asset,"state")) && field(asset,"contentType").startsWith("image/")) return true;
        return false;
    }

    @Override
    public List<String> inspect(ChannelMapper.Connection c,Query q,ObjectNode result,boolean vision) {
        if (q.kind()==Kind.POST_IMAGE) {
            if (!vision) {
                result.put("visual","MODEL_DOES_NOT_SUPPORT_IMAGES");
                return List.of();
            }
            verify(c);
            var image=client.photo(c.accountId(),q.message(),q.offset());
            var material=reader.read(c.ownerId(),image.contentType().substring(6),image.bytes(),0,true,false);
            if (!post(c.accountId(),q).properties().stream().allMatch(e->e.getValue().equals(result.get(e.getKey()))))
                throw new IllegalArgumentException();
            verify(c);
            result.put("index",q.offset()).set("contentEvidence",material.evidence());
            return material.images();
        }
        if (result.path("type").asInt(0)==34) return List.of(); // Native voice has its own verified ASR path.
        for (var item:result.path("assets")) {
            if (!"available".equals(field(item,"state")) || field(item,"id").isBlank()) continue;
            String mime=field(item,"contentType");
            if (mime.startsWith("text/") && item.has("text")) {
                result.putObject("contentEvidence").put("text",field(item,"text")).put("offset",q.offset());
                return List.of();
            }
            String kind=MediaFormat.kind(field(item,"filename"),mime);
            if (!(q.imageOnly() ? MediaReader.IMAGES : MediaReader.TYPES).contains(kind)) continue;
            if (!vision && MediaReader.IMAGES.contains(kind)) {
                result.put("visual","MODEL_DOES_NOT_SUPPORT_IMAGES");
                return List.of();
            }
            if (!audio.readable(c)) throw new IllegalArgumentException();
            String account=c.accountId();
            var bytes=client.attachment(account,item);
            var material=reader.read(c.ownerId(),kind,bytes,q.offset(),vision,true,()->
                    audio.readable(c) && field(result,"fingerprint").equals(fingerprint(original(account,q.thread(),q.message()))));
            verify(c);
            if (!audio.readable(c) || !field(result,"fingerprint").equals(fingerprint(original(account,q.thread(),q.message()))))
                throw new IllegalArgumentException();
            result.put("inspectedAsset",field(item,"id")).set("contentEvidence",material.evidence());
            return material.images();
        }
        return List.of();
    }

    private ObjectNode detail(ChannelMapper.Connection connection, Query q) {
        String account=connection.accountId();
        var path="/messages/"+segment(q.message());
        var row=client.read(account,path);
        if (!q.message().equals(field(row,"id")) || !q.thread().equals(field(row,"threadId"))
                || (row.hasNonNull("accountId") && !account.equals(field(row,"accountId"))))
            throw new IllegalArgumentException();
        var out=message(row,true);
        if (out.path("unavailable").asBoolean(false)) return out;
        if (q.kind()==Kind.MEDIA) {
            if (q.receivedSender()!=null && (assetKind(row).isEmpty() || q.imageOnly() && !"image".equals(assetKind(row))
                    || !"incoming".equals(field(row,"direction"))
                    || !q.receivedSender().equals(field(row,"senderId")))) throw new IllegalArgumentException();
            var media=client.read(account,path+"/media");
            var assets=out.putArray("assets");
            if (!media.path("items").isArray()) throw new IllegalArgumentException();
            for (var asset:media.path("items")) {
                if (!account.equals(field(asset,"accountId")) || !q.message().equals(field(asset,"messageId")))
                    throw new IllegalArgumentException();
                if (q.receivedSender()!=null && (!assetKind(row).equals(field(asset,"kind"))
                        || q.imageOnly() && !field(asset,"contentType").startsWith("image/"))) continue;
                var preview=fields(asset,"id","filename","kind","contentType","state","byteLength","actualVariant","reason","sha256");
                if (field(asset,"contentType").startsWith("text/") && "available".equals(field(asset,"state"))
                        && !field(asset,"id").isBlank()) {
                    var text=client.textAsset(account,field(asset,"id"),q.offset());
                    if (!ChannelInbox.linkCode(text.strip())) preview.put("text",text);
                    if (text.length()>=4095) out.put("nextOffset",q.offset()+text.length());
                }
                if (row.path("type").asInt(0)==34 && !out.has("transcript") && audio.permitted(connection)) {
                    try {
                        var recording=audio.read(account,q.message(),asset);
                        if (recording!=null) {
                            var text=audio.hear(connection,recording);
                            var latest=client.read(account,path);
                            if (!fingerprint(row).equals(fingerprint(latest)) || latest.hasNonNull("recall"))
                                throw new IllegalArgumentException();
                            out.put("transcript",text).put("transcriptSource","ASR");
                            preview.put("sha256",recording.digest());
                        }
                    } catch (org.springframework.web.server.ResponseStatusException unavailable) {
                        preview.put("transcription","UNAVAILABLE");
                    }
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
            if (WechatMessage.mediaKind(row)!=null) out.put("media",true);
            var quote=row.path("quote");
            if (!"recalled".equals(field(quote,"state")) && field(quote,"serverId").matches("[1-9][0-9]{0,19}"))
                out.put("quotedServerId",field(quote,"serverId"));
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
