package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelEndpoint;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelInbox.Peer;
import com.linkmind.channel.ChannelInbox;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.wechat.WechatMessage.field;
import static com.linkmind.channel.wechat.WechatMessage.valid;

@Service
@org.springframework.core.annotation.Order(0)
class WechatDirectory implements ChannelEndpoint {
    private static final Logger log = LoggerFactory.getLogger(WechatDirectory.class);
    private final WechatChannel channel;
    private final WechatClient client;
    private final ChannelInbox inbox;
    private final WechatArchive archive;
    private final AtomicBoolean syncing = new AtomicBoolean();
    private volatile Instant refreshAfter = Instant.MIN;
    private volatile String state = "LOADING";

    WechatDirectory(WechatChannel channel, WechatClient client, ChannelInbox inbox, WechatArchive archive) {
        this.channel = channel;
        this.client = client;
        this.inbox = inbox;
        this.archive = archive;
    }

    public String application() { return "wechat"; }
    public String label() { return "微信"; }
    public Reader reader() { return archive; }
    public boolean supportsBatch() { return true; }
    public boolean configuredFor(String owner) { return channel.configuredFor(owner); }
    public String status(String owner) { return channel.status(owner); }
    public void enable(String owner,com.linkmind.model.ModelCatalog.Choice choice,UUID connection,Long version) {
        channel.enable(owner,choice,connection,version);
    }
    public void disable(String owner, UUID connection, long version) { channel.disable(owner,connection,version); }

    public boolean currentQuestion(ChannelMapper.Connection source,ChannelMapper.Inbound event) {
        return channel.currentQuestion(source,event);
    }

    public String refresh(String owner) {
        if (!channel.configuredFor(owner)) return "UNCONFIGURED";
        if (Instant.now().isAfter(refreshAfter) && syncing.compareAndSet(false, true)) {
            Thread.startVirtualThread(() -> {
                try {
                    var started = OffsetDateTime.now();
                    var connection = channel.directoryAccount(owner);
                    var snapshot = read(connection.accountId(), connection.ownUsername());
                    // A login may change while traversing the catalogue. Verify it again before applying any rows.
                    var account = client.read(connection.accountId(), "");
                    if (!connection.accountId().equals(field(account, "id"))
                            || !connection.ownUsername().equals(field(account, "ownUsername"))
                            || !account.path("authenticated").asBoolean(false)) {
                        state = "UNAVAILABLE";
                        return;
                    }
                    inbox.syncDirectory(connection, List.of(
                            new ChannelInbox.DirectoryPage("direct",snapshot.direct(),snapshot.directComplete()),
                            new ChannelInbox.DirectoryPage("group",snapshot.groups(),snapshot.groupsComplete())),
                            snapshot.departedGroups(),started);
                    state = snapshot.directComplete() && snapshot.groupsComplete() ? "READY" : "PARTIAL";
                } catch (RuntimeException failure) {
                    log.debug("WeChat directory temporarily unavailable ({})", failure.getClass().getSimpleName());
                    state = "UNAVAILABLE";
                } finally {
                    refreshAfter = Instant.now().plusSeconds(6);
                    syncing.set(false);
                }
            });
        }
        return state;
    }

    private Snapshot read(String account, String ownUsername) {
        var contacts = page(account, "/contacts?relation=friend&blocked=false");
        var directHistory = page(account, "/threads?kind=direct");
        var groups = page(account, "/groups?");
        var friends = new LinkedHashMap<String, String>();
        for (JsonNode contact : contacts.rows()) {
            String id = field(contact, "id");
            if (valid(id, 1024) && !id.equals(ownUsername) && WechatMessage.friend(id, contact)) {
                friends.put(id, WechatArchive.name(contact, "remark", "displayName", "nickname"));
            }
        }

        for (JsonNode thread : directHistory.rows()) {
            String id = field(thread, "id");
            if ("direct".equals(field(thread, "kind")) && friends.containsKey(id) && friends.get(id).isBlank()) {
                friends.put(id, title(thread, "微信好友"));
            }
        }
        var directPeers = new ArrayList<Peer>();
        friends.forEach((id, name) -> directPeers.add(new Peer(id, "direct", name.isBlank() ? "微信好友" : name)));
        var groupPeers = new LinkedHashMap<String, Peer>();
        var departed = new HashSet<String>();
        for (JsonNode group : groups.rows()) {
            String id = field(group, "id");
            if (!valid(id, 1024)) continue;
            var membership = group.path("isInGroup");
            if (!membership.isBoolean()) {
                try {
                    var detail = client.read(account, "/groups/" + segment(id));
                    if (!id.equals(field(detail, "id"))) continue;
                    membership = detail.path("isInGroup");
                } catch (WechatClient.Unavailable failure) {
                    if (failure.status != 404) throw failure;
                    continue;
                }
            }
            if (membership.isBoolean() && !membership.asBoolean()) departed.add(id);
            else groupPeers.put(id, new Peer(id, "group", title(group, "微信群聊")));
        }
        departed.forEach(groupPeers::remove);
        return new Snapshot(List.copyOf(directPeers), contacts.complete() && directHistory.complete(),
                List.copyOf(groupPeers.values()), groups.complete(), Set.copyOf(departed));
    }

    private Page page(String account, String path) {
        String limit = path.endsWith("?") ? "limit=200" : "&limit=200";
        var rows = new ArrayList<JsonNode>();
        var cursors = new HashSet<String>();
        String cursor = "";
        boolean complete = true;
        do {
            var page = client.read(account, path + limit + (cursor.isEmpty() ? "" : "&cursor=" + segment(cursor)));
            if (!page.path("items").isArray() || !page.has("nextCursor")) throw new WechatClient.Unavailable(0);
            complete &= page.path("coverage").path("partial").isBoolean()
                    && !page.path("coverage").path("partial").asBoolean();
            page.path("items").forEach(rows::add);
            cursor = field(page, "nextCursor");
            if (!cursor.isEmpty() && !cursors.add(cursor)) throw new WechatClient.Unavailable(0);
        } while (!cursor.isEmpty());
        return new Page(rows, complete);
    }

    private static String title(JsonNode item, String fallback) {
        String name = field(item, "displayName");
        return valid(name, 160) && !name.startsWith("wxid_") && !name.endsWith("@chatroom") ? name : fallback;
    }

    private record Page(List<JsonNode> rows, boolean complete) {}
    record Snapshot(List<Peer> direct, boolean directComplete, List<Peer> groups, boolean groupsComplete,
                    Set<String> departedGroups) {}
}
