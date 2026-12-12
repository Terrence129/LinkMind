package com.linkmind.channel;

import com.linkmind.channel.activity.ActivityController;
import com.linkmind.channel.activity.ActivityMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.conversation.work.WorkView;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelCatalog.Choice;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping({"/api/wechat","/api/channel"})
class ChannelController {
    private final LocalAccess access;
    private final List<ChannelEndpoint> endpoints;
    private final ChannelMapper mapper;
    private final NoticeMapper notices;
    private final NoticeService instructions;
    private final ChannelInbox inbox;
    private final ConversationSchema schema;
    private final ChannelTurns channels;
    private final ActivityMapper activity;

    ChannelController(LocalAccess access, List<ChannelEndpoint> endpoints, ChannelMapper mapper, ChannelInbox inbox, NoticeMapper notices, NoticeService instructions,
                     ConversationSchema schema, ChannelTurns channels,
                     ActivityMapper activity) {
        this.access = access;
        this.endpoints = List.copyOf(endpoints);
        this.mapper = mapper;
        this.notices = notices;
        this.instructions = instructions;
        this.inbox = inbox;
        this.schema = schema;
        this.channels = channels;
        this.activity = activity;
    }

    @GetMapping
    View view(HttpServletRequest request) {
        String owner = owner(request);
        var selected=endpoint(owner);
        String directoryStatus = selected.map(e -> e.refresh(owner)).orElse("UNCONFIGURED");
        var link = mapper.ownerLink(owner).filter(l -> l.subjectId()!=null);
        String linked = link.map(ChannelMapper.OwnerLink::threadId).orElse(null);
        return new View(mapper.connection(owner).map(ChannelMapper.Connection::ownUsername).orElse(null),mapper.permissions(owner).orElse(null),mapper.overrides(owner),selected.map(e -> e.status(owner)).orElse("UNCONFIGURED"), mapper.connection(owner).map(ChannelMapper.Connection::enabled).orElse(false),
                directoryStatus, link.map(ChannelMapper.OwnerLink::subjectId).orElse(null), mapper.threads(owner).stream().map(thread -> new ThreadView(thread.conversationId(),
                        thread.title(), thread.kind(), thread.guidance(), thread.threadId().equals(linked))).toList());
    }

    @PostMapping("/permissions")
    View permissions(HttpServletRequest request, @RequestBody ChannelMapper.Permissions permissions) {
        String owner=owner(request);
        if (endpoint(owner).filter(e -> e.configuredFor(owner)).isEmpty()) throw ChannelInbox.inactive();
        inbox.permissions(owner,permissions,null);
        return view(request);
    }

    record ResourceChange(ChannelMapper.Permissions permissions,ChannelMapper.Access access) {}

    @PostMapping("/resource-access")
    View resourceAccess(HttpServletRequest request, @RequestBody ResourceChange change) {
        String owner=owner(request);
        if (endpoint(owner).filter(e -> e.configuredFor(owner)).isEmpty() || change.access()==null) throw ChannelInbox.inactive();
        inbox.permissions(owner,change.permissions(),change.access());
        return view(request);
    }

    @GetMapping("/notices")
    List<NoticeMapper.Notice> notices(HttpServletRequest request, @RequestParam UUID main) {
        return notices.list(owner(request),main);
    }

    @GetMapping("/notices/{id}")
    NoticeMapper.Notice notice(HttpServletRequest request, @PathVariable UUID id) {
        return notices.find(owner(request),id).orElseThrow(ChannelInbox::missing);
    }

    @PostMapping("/notices/{id}")
    NoticeMapper.Notice review(HttpServletRequest request, @PathVariable UUID id,
                               @RequestBody NoticeService.Action action) {
        return instructions.review(owner(request),id,action);
    }

    @PostMapping("/enable")
    View enable(HttpServletRequest request, @RequestBody Choice choice) {
        String owner=owner(request);
        endpoint(owner).orElseThrow(() -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"应用连接未配置"))
                .enable(owner,choice);
        return view(request);
    }

    @PostMapping("/disable")
    View disable(HttpServletRequest request) {
        String owner=owner(request);
        endpoint(owner).orElseThrow(ChannelInbox::inactive).disable(owner);
        return view(request);
    }

    @GetMapping("/threads/{id}")
    List<ActivityController.Record> threadActivity(HttpServletRequest request, @PathVariable UUID id) {
        String owner = owner(request);
        mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        boolean configured = endpoint(owner).filter(e -> e.configuredFor(owner)).isPresent();
        return activity.records(owner, null, id, null, false, null, null, 30).stream()
                .map(row -> ActivityController.view(row, configured)).toList();
    }

    @PutMapping("/work/{work}/sources/{thread}")
    WorkView saveSource(HttpServletRequest request, @PathVariable UUID work, @PathVariable UUID thread,
                                          @RequestBody WatchChange change) {
        String owner = owner(request);
        if (endpoint(owner).filter(e -> e.configuredFor(owner)).isEmpty()) throw ChannelInbox.inactive();
        return channels.saveChannelSource(owner, work, thread, change.version(),
                change.replyScope() == null ? null : change.replyScope().strip());
    }

    @DeleteMapping("/work/{work}/sources/{thread}")
    WorkView removeSource(HttpServletRequest request, @PathVariable UUID work, @PathVariable UUID thread,
                                            @RequestParam long version) {
        return channels.removeChannelSource(owner(request), work, thread, version);
    }

    @PostMapping("/threads/{id}/owner-link")
    ChannelInbox.Challenge link(HttpServletRequest request, @PathVariable UUID id) {
        String owner = owner(request);
        if (endpoint(owner).filter(e -> e.configuredFor(owner)).isEmpty()) throw ChannelInbox.inactive();
        return inbox.beginLink(owner, id);
    }

    @PostMapping("/threads/{id}/owner-unlink")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlink(HttpServletRequest request, @PathVariable UUID id) {
        inbox.unlink(owner(request), id);
    }

    @PostMapping("/threads/{id}/scope")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void scope(HttpServletRequest request, @PathVariable UUID id, @RequestBody Text body) {
        String owner = owner(request);
        if (body.text() == null || body.text().length() > 4000 || body.text().indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "回复范围最多 4000 字");
        }
        inbox.scope(owner, id, body.text().strip());
    }

    @PostMapping("/questions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void answer(HttpServletRequest request, @PathVariable UUID id, @RequestBody Answer body) {
        String owner = owner(request);
        if (endpoint(owner).filter(e -> e.configuredFor(owner)).isEmpty()) throw ChannelInbox.inactive();
        if (body.text()==null || body.text().isBlank() || body.text().length()>2000 || body.text().indexOf(0)>=0 || body.turn() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入不超过 2000 字的答复");
        }
        inbox.answer(owner, id, body.turn(), body.text().strip());
    }

    private java.util.Optional<ChannelEndpoint> endpoint(String owner) {
        var binding=mapper.connection(owner);
        var matches=endpoints.stream().filter(e -> binding
                .map(c -> c.application().equals(e.application())).orElseGet(() -> e.configuredFor(owner))).toList();
        return matches.size()==1 ? java.util.Optional.of(matches.getFirst()) : java.util.Optional.empty();
    }

    private String owner(HttpServletRequest request) {
        String owner = access.requireOwner(request);
        try {
            schema.ensureReady();
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "会话存储暂不可用");
        }
        return owner;
    }

    record View(String account,ChannelMapper.Permissions permissions,List<ChannelMapper.Access> overrides,String status, boolean enabled, String directoryStatus, String ownerSubject, List<ThreadView> threads) {}
    record ThreadView(UUID id, String title, String kind, String guidance, boolean ownerLinked) {}
    record WatchChange(long version, String replyScope) {}
    record Text(String text) {}
    record Answer(UUID turn, String text) {}
}
