package com.linkmind.channel;

import com.linkmind.channel.ChannelEndpoint.Directory;
import com.linkmind.channel.ChannelEndpoint.Face;
import com.linkmind.channel.ChannelEndpoint.Message;
import com.linkmind.channel.ChannelEndpoint.Preview;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.account.AccountAccess;
import com.linkmind.media.MediaFormat;
import com.linkmind.media.MediaReader;
import org.springframework.core.io.ByteArrayResource;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** The signed-in owner's view of the connected account, separate from agent grants and activity. */
@RestController
@RequestMapping("/api/channel")
class ChannelBrowser {
    private final AccountAccess access;
    private final ChannelMapper mapper;
    private final List<ChannelEndpoint> endpoints;
    private final ManualActionMapper manual;
    private final tools.jackson.databind.ObjectMapper json;

    ChannelBrowser(AccountAccess access, ChannelMapper mapper, List<ChannelEndpoint> endpoints,ManualActionMapper manual,tools.jackson.databind.ObjectMapper json) {
        this.manual=manual;
        this.json=json;
        this.access = access;
        this.mapper = mapper;
        this.endpoints = List.copyOf(endpoints);
    }

    record App(String id, String label) {}
    record Summary(String text, String createdAt) {}
    record ThreadRow(UUID id, String title, String kind, boolean ownerLinked, Summary preview, List<Face> faces,
                     Integer agentUnread, Set<String> agentUnreadIds) {}
    record Inbox(List<App> apps, String application, String account, String avatar, String status, String directoryStatus,
                 boolean previewsAvailable, String unreadStatus, List<ThreadRow> threads) {}

    @GetMapping("/apps")
    List<App> apps() {
        return endpoints.stream().map(e -> new App(e.application(), e.label())).toList();
    }

    @GetMapping("/inbox")
    Inbox inbox(HttpServletRequest request, @RequestParam(required = false) String app,
                @RequestParam(required = false) UUID thread) {
        String owner = access.requireWorkspace(request);
        var apps = apps();
        var routes=mapper.connections(owner);
        String selected=app!=null ? app : routes.size()==1 ? routes.getFirst().application() : apps.getFirst().id();
        var binding=routes.stream().filter(c -> c.application().equals(selected)).findFirst();
        var endpoint = endpoint(selected);
        if (!endpoint.configuredFor(owner)) {
            return new Inbox(apps, selected, null, null, "UNCONFIGURED", "UNCONFIGURED", false, "UNAVAILABLE", List.of());
        }
        String directory = endpoint.refresh(owner);
        String status = endpoint.status(owner);
        if (binding.isEmpty()) return new Inbox(apps, selected, null, null, status, directory, false, "UNAVAILABLE", List.of());
        var connection = binding.get();
        var available = mapper.threads(owner,connection.id());
        Directory previews;
        try {
            previews = endpoint.reader().previews(connection, available.stream().map(ChannelMapper.Thread::threadId)
                    .collect(Collectors.toUnmodifiableSet()));
        } catch (RuntimeException offline) {
            previews = null;
        }
        var linked = mapper.ownerLink(owner,connection.id()).filter(l -> l.subjectId() != null)
                .map(ChannelMapper.OwnerLink::threadId).orElse(null);
        var recent = previews == null ? Map.<String, Preview>of() : previews.threads();
        var incoming = previews == null ? null : previews.incoming();
        var selectedUnread = new java.util.HashSet<String>();
        String selectedThread = available.stream().filter(t -> t.conversationId().equals(thread))
                .map(ChannelMapper.Thread::threadId).findFirst().orElse(null);
        var unread = incoming == null ? null : agentUnread(connection, incoming, selectedThread, selectedUnread);
        var threads = available.stream().map(t -> {
            var preview = recent.get(t.threadId());
            String title = preview != null && !preview.title().isBlank() ? preview.title() : t.title();
            var faces = preview != null && !preview.members().isEmpty() ? preview.members() : List.of(new Face(title, t.threadId()));
            return new ThreadRow(t.conversationId(), title, t.kind(), t.threadId().equals(linked),
                    preview == null ? null : new Summary(preview.text(), preview.createdAt()),
                    faces.stream().map(f -> new Face(f.name(), picture(connection, t.conversationId(), f.avatar()))).toList(),
                    unread == null ? null : unread.getOrDefault(t.threadId(), 0),
                    t.conversationId().equals(thread) ? selectedUnread : null);
        }).toList();
        checkBinding(connection);
        Face account = previews == null ? new Face("", null) : previews.account();
        return new Inbox(apps, selected, account.name().isBlank() ? "本账号" : account.name(),
                picture(connection, null, account.avatar()), status, directory, previews != null,
                incoming == null ? "UNAVAILABLE" : incoming.partial() ? "PARTIAL" : "READY", threads);
    }

    private Map<String, Integer> agentUnread(Connection connection, ChannelEndpoint.Incoming incoming,
                                             String selected, Set<String> selectedUnread) {
        if (selected != null) selectedUnread.addAll(incoming.ids().getOrDefault(selected, Set.of()));
        var counts = new HashMap<String, Integer>();
        incoming.ids().forEach((thread, ids) -> counts.put(thread, ids.size()));
        // The model can accept input even when the application's message snapshot hasn't changed.
        for (var read : mapper.agentReads(connection.ownerId(), connection.id())) {
            if (incoming.ids().getOrDefault(read.threadId(), Set.of()).contains(read.messageId())) {
                counts.merge(read.threadId(), -1, Integer::sum);
                if (read.threadId().equals(selected)) selectedUnread.remove(read.messageId());
            }
        }
        return counts;
    }

    record Messages(List<Message> messages, String nextCursor, boolean partial, Set<String> sent,
                    String originalId, Message anchor,Set<String> manual, String source, Long mediaVersion) {}

    @GetMapping("/threads/{id}/messages")
    Messages messages(HttpServletRequest request, @PathVariable UUID id, @RequestParam(required = false) String cursor,
                      @RequestParam(required = false) UUID entry,
                      @RequestParam(defaultValue = "false") boolean history) {
        String owner = access.requireWorkspace(request);
        if (cursor != null && (cursor.isBlank() || cursor.length() > 8192 || entry != null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "消息分页位置无效");
        }
        var connection = mapper.forThread(owner,id).orElseThrow(ChannelInbox::missing);
        var endpoint = endpoint(connection.application());
        if (!endpoint.configuredFor(owner)) throw ChannelInbox.missing();
        var thread = thread(owner, id);
        String original = entry == null ? null : mapper.originalMessage(owner, id, entry).orElseThrow(ChannelInbox::missing);
        ChannelEndpoint.Page page;
        try {
            var reader=endpoint.reader();
            page = history ? reader.history(connection,thread,cursor,original)
                           : reader.messages(connection,thread,cursor,original);
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法读取消息，请检查应用登录状态后重试");
        }
        checkBinding(connection);
        if (!thread.threadId().equals(thread(owner, id).threadId())) throw ChannelInbox.missing();
        var ids = page.messages().stream().filter(m -> "outgoing".equals(m.direction()))
                .map(Message::serverId).filter(s -> !s.isBlank()).distinct().toList();
        Set<String> sent = ids.isEmpty() ? Set.of() : mapper.sentMessages(owner, id, ids);
        Long mediaVersion = connection.enabled() && "wechat".equals(connection.application())
                ? mapper.permissions(owner, connection.id()).filter(p -> p.mediaRead() && p.version() == connection.version())
                    .map(p -> p.version()).orElse(null) : null;
        return new Messages(page.messages().stream().map(m -> display(connection, id, m)).toList(),
                page.nextCursor(), page.partial(), sent, original, display(connection, id, page.anchor()),
                ids.isEmpty()?Set.of():manual.manual(owner,id,json.writeValueAsString(ids)),page.source(),mediaVersion);
    }

    private Message display(Connection connection, UUID thread, Message m) {
        return m == null ? null : new Message(m.id(), m.serverId(), m.sender(), picture(connection, thread, m.avatar()),
                m.direction(), m.createdAt(), m.text(), m.quote(), m.sticker(), m.actions(), m.revision(), m.share(), m.media());
    }

    // Like messages(), this is the signed-in account holder's view. Never turn this into an agent URL.
    @GetMapping("/threads/{id}/attachment")
    ResponseEntity<ByteArrayResource> attachment(HttpServletRequest request,@PathVariable UUID id,
            @RequestParam String message,@RequestParam String revision,@RequestParam(defaultValue="0") int index,
            @RequestParam(defaultValue="false") boolean preview) {
        String owner=access.requireWorkspace(request);
        var c=mapper.forThread(owner,id).orElseThrow(ChannelInbox::missing);
        var endpoint=endpoint(c.application());
        var selected=thread(owner,id);
        if (!endpoint.configuredFor(owner) || !c.id().equals(selected.connectionId()) || index<0 || index>=6
                || message.isBlank() || message.length()>1024 || revision.isBlank() || revision.length()>128)
            throw ChannelInbox.missing();
        ChannelEndpoint.Content content;
        try {
            content=endpoint.reader().attachment(c,selected,message,revision,index,preview);
        } catch (RuntimeException unavailable) { throw ChannelInbox.missing(); }
        checkBinding(c);
        var latest=thread(owner,id);
        if (!selected.connectionId().equals(latest.connectionId()) || !selected.threadId().equals(latest.threadId())
                || content.bytes().length==0 || content.bytes().length>25*1024*1024) throw ChannelInbox.missing();
        var file=content.file();
        String mime=MediaFormat.detect(content.bytes(),file.name(),file.type()+"/");
        var response=ResponseEntity.ok().header("Cache-Control","private, no-store")
                .header("X-Content-Type-Options","nosniff").header("Content-Security-Policy","default-src 'none'; sandbox");
        if (preview) {
            if ("application/octet-stream".equals(mime)) throw ChannelInbox.missing();
            response.header("Content-Type",mime);
        } else {
            String kind=MediaFormat.silk(content.bytes())?"silk":MediaFormat.kind(file.name(),mime);
            String suffix=MediaReader.TYPES.contains(kind)?kind:"bin";
            response.contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .header("Content-Disposition","attachment; filename=attachment."+suffix);
        }
        return response.body(new ByteArrayResource(content.bytes()));
    }

    @GetMapping("/threads/{id}/typing")
    boolean typing(HttpServletRequest request, @PathVariable UUID id) {
        return mapper.typing(access.requireWorkspace(request), id);
    }

    @GetMapping("/threads/{id}/sticker")
    ResponseEntity<byte[]> sticker(HttpServletRequest request, @PathVariable UUID id, @RequestParam String message) {
        String owner = access.requireWorkspace(request);
        var c = mapper.forThread(owner,id).orElseThrow(ChannelInbox::missing);
        var endpoint = endpoint(c.application());
        if (!endpoint.configuredFor(owner)) throw ChannelInbox.missing();
        var selected = thread(owner, id);
        ChannelEndpoint.Picture picture;
        try {
            picture = endpoint.reader().sticker(c, selected, message);
        } catch (RuntimeException unavailable) {
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        checkBinding(c);
        thread(owner, id);
        return image(picture);
    }

    // Only resolve subjects observed in this owner's directory or messages. Never proxy a caller-supplied username.
    private record Portrait(String owner, UUID connection, String application, String account, String username, UUID thread, String subject) {}
    private final LinkedHashMap<UUID, Portrait> portraits = new LinkedHashMap<>(128, .75f, true);

    private String picture(Connection c, UUID thread, String subject) {
        if (subject == null || subject.isBlank() || subject.length() > 1024) return null;
        var portrait = new Portrait(c.ownerId(), c.id(), c.application(), c.accountId(), c.ownUsername(), thread, subject);
        var key = UUID.nameUUIDFromBytes(portrait.toString().getBytes(StandardCharsets.UTF_8));
        synchronized (portraits) {
            portraits.put(key, portrait);
            if (portraits.size() > 8192) portraits.pollFirstEntry();
        }
        return key.toString();
    }

    @GetMapping("/avatars/{key}")
    ResponseEntity<byte[]> avatar(HttpServletRequest request, @PathVariable UUID key) {
        String owner = access.requireWorkspace(request);
        Portrait portrait;
        synchronized (portraits) { portrait = portraits.get(key); }
        if (portrait == null || !portrait.owner().equals(owner)) throw ChannelInbox.missing();
        var c = mapper.connection(owner,portrait.connection()).filter(row -> row.id().equals(portrait.connection()) && row.application().equals(portrait.application())
                && row.accountId().equals(portrait.account()) && row.ownUsername().equals(portrait.username()))
                .orElseThrow(ChannelInbox::missing);
        var endpoint = endpoint(c.application());
        if (!endpoint.configuredFor(owner)) throw ChannelInbox.missing();
        if (portrait.thread() != null) thread(owner, portrait.thread());
        ChannelEndpoint.Picture picture;
        try {
            picture = endpoint.reader().avatar(c, portrait.subject());
        } catch (RuntimeException unavailable) {
            return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        }
        checkBinding(c);
        if (portrait.thread() != null) thread(owner, portrait.thread());
        return image(picture);
    }

    private ResponseEntity<byte[]> image(ChannelEndpoint.Picture picture) {
        if (picture == null) return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(picture.contentType())).body(picture.bytes());
    }

    private ChannelEndpoint endpoint(String application) {
        return endpoints.stream().filter(e -> e.application().equals(application)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "此应用尚未接入"));
    }

    private ChannelMapper.Thread thread(String owner, UUID id) {
        return mapper.ownedThread(owner, id).filter(ChannelMapper.Thread::available).orElseThrow(ChannelInbox::missing);
    }

    private void checkBinding(Connection prior) {
        mapper.connection(prior.ownerId(),prior.id()).filter(c -> c.id().equals(prior.id()) && c.application().equals(prior.application())
                && c.accountId().equals(prior.accountId()) && c.ownUsername().equals(prior.ownUsername())
                && c.version() == prior.version()).orElseThrow(ChannelInbox::missing);
    }
}
