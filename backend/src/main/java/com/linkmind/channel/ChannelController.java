package com.linkmind.channel;

import com.linkmind.channel.activity.ActivityController;
import com.linkmind.channel.activity.ActivityMapper;
import com.linkmind.conversation.channel.ChannelTurns;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.notice.NoticeService;
import com.linkmind.conversation.work.WorkView;
import com.linkmind.account.AccountAccess;
import com.linkmind.model.ModelCatalog.Choice;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping({"/api/wechat","/api/channel"})
record ChannelController(AccountAccess access, List<ChannelEndpoint> endpoints, ChannelMapper mapper,
                         ChannelInbox inbox, NoticeMapper notices, NoticeService instructions,
                         ChannelTurns channels, ActivityMapper activity, ChannelReplies replies, OwnerContact.Routes routes) {
    ChannelController {
        endpoints = List.copyOf(endpoints);
    }

    @GetMapping
    View view(HttpServletRequest request) {
        String owner = access.requireWorkspace(request);
        return view(owner,application(request,owner));
    }

    private String application(HttpServletRequest request,String owner) {
        if (request.getRequestURI().startsWith("/api/wechat")) return "wechat";
        String app=request.getParameter("app");
        if (app!=null) return app;
        var routes=mapper.connections(owner);
        if (routes.size()==1) return routes.getFirst().application();
        if (routes.size()>1) throw new ResponseStatusException(HttpStatus.CONFLICT,"请选择应用");
        return endpoints.stream().filter(e -> e.configuredFor(owner)).map(ChannelEndpoint::application).findFirst().orElse(null);
    }

    private View view(String owner,String app) {
        var selected=endpoints.stream().filter(e -> e.application().equals(app)).findFirst();
        String directory=selected.map(e -> e.refresh(owner)).orElse("UNCONFIGURED");
        String state=selected.map(e -> e.status(owner)).orElse("UNCONFIGURED");
        var binding=mapper.application(owner,app);
        if (binding.isEmpty()) return new View(app,selected.map(ChannelEndpoint::label).orElse(app),null,null,null,List.of(),state,false,directory,null,null,List.of());
        var c=binding.get();
        var link=mapper.ownerLink(owner,c.id()).filter(l -> l.subjectId()!=null);
        String linked=link.map(ChannelMapper.OwnerLink::threadId).orElse(null);
        return new View(app,c.label(),mapper.replies(owner,c.id()).orElse(null),c.ownUsername(),mapper.permissions(owner,c.id()).orElse(null),
                mapper.overrides(owner,c.id()),state,c.enabled(),directory,link.map(ChannelMapper.OwnerLink::subjectId).orElse(null),link.map(ChannelMapper.OwnerLink::questionMode).orElse(null),
                mapper.threads(owner,c.id()).stream().map(thread -> new ThreadView(thread.conversationId(),
                        thread.title(),thread.kind(),thread.guidance(),thread.guidanceRevision(),thread.threadId().equals(linked))).toList());
    }

    @GetMapping("/accounts")
    List<View> accounts(HttpServletRequest request) {
        String owner=access.requireWorkspace(request);
        return mapper.connections(owner).stream().map(c -> view(owner,c.application())).toList();
    }

    @PostMapping("/replies")
    View replies(HttpServletRequest request, @RequestBody ChannelMapper.Replies settings) {
        String owner = access.requireWorkspace(request);
        var selected=control(request,owner,settings.connection());
        replies.save(owner, settings);
        return view(owner,selected.application());
    }

    record QuestionMode(UUID connection,long version,String mode) {}

    @PostMapping("/question-mode")
    View preference(HttpServletRequest request,@RequestBody QuestionMode change) {
        String owner=access.requireWorkspace(request);
        var selected=byId(request,owner,change.connection());
        if (change.mode()==null || !java.util.Set.of("AUTO","PREFER","MUTE").contains(change.mode())
                || routes.preference(owner,change.connection(),change.version(),change.mode())!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"本人配对或设置已变化，请刷新后核对");
        return view(owner,selected.application());
    }

    @PostMapping("/permissions")
    View permissions(HttpServletRequest request, @RequestBody ChannelMapper.Permissions permissions) {
        String owner=access.requireWorkspace(request);
        var selected=checkGrants(request,owner,permissions,null);
        inbox.permissions(owner,permissions,null);
        return view(owner,selected.application());
    }

    private ChannelEndpoint checkGrants(HttpServletRequest request,String owner, ChannelMapper.Permissions grants, ChannelMapper.Access resource) {
        var selected=control(request,owner,grants.connection());
        if (!selected.supports(grants,resource))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"此应用不支持所选权限");
        return selected;
    }

    record ResourceChange(ChannelMapper.Permissions permissions,ChannelMapper.Access access) {}

    @PostMapping("/resource-access")
    View resourceAccess(HttpServletRequest request, @RequestBody ResourceChange change) {
        String owner=access.requireWorkspace(request);
        if (change.access()==null) throw ChannelInbox.inactive();
        var selected=checkGrants(request,owner,change.permissions(),change.access());
        inbox.permissions(owner,change.permissions(),change.access());
        return view(owner,selected.application());
    }

    @PostMapping("/threads/batch")
    View batch(HttpServletRequest request, @RequestBody ChannelInbox.Batch change) {
        String owner = access.requireWorkspace(request);
        var selected=control(request,owner,change.connection());
        if (!selected.supportsBatch()) throw ChannelInbox.inactive();
        inbox.batch(owner, change);
        return view(owner,selected.application());
    }

    @GetMapping("/notices")
    List<NoticeMapper.Notice> notices(HttpServletRequest request, @RequestParam UUID main) {
        return notices.list(access.requireWorkspace(request),main);
    }

    @GetMapping("/notices/{id}")
    NoticeMapper.Notice notice(HttpServletRequest request, @PathVariable UUID id) {
        return notices.find(access.requireWorkspace(request),id).orElseThrow(ChannelInbox::missing);
    }

    @PostMapping("/notices/{id}")
    NoticeMapper.Notice review(HttpServletRequest request, @PathVariable UUID id,
                               @RequestBody NoticeService.Action action) {
        return instructions.review(access.requireWorkspace(request),id,action);
    }

    record Enable(String application, UUID connection, Long version, String provider, String model) {}

    @PostMapping("/enable")
    View enable(HttpServletRequest request, @RequestBody Enable change) {
        String owner=access.requireWorkspace(request);
        String app=change.application()==null ? application(request,owner) : change.application();
        if ((request.getParameter("app")!=null || request.getRequestURI().startsWith("/api/wechat"))
                && !java.util.Objects.equals(application(request,owner),app))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"账号和应用不匹配");
        var selected=change.connection()!=null ? control(request,owner,change.connection()) :
                endpoints.stream().filter(e -> e.application().equals(app) && e.configuredFor(owner)).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"应用连接未配置"));
        if (change.application()!=null && !selected.application().equals(change.application()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"应用已变化，请刷新后核对");
        selected.enable(owner,new Choice(change.provider(),change.model()),change.connection(),change.version());
        return view(owner,selected.application());
    }

    @PostMapping("/disable")
    View disable(HttpServletRequest request, @RequestBody Disable binding) {
        String owner=access.requireWorkspace(request);
        var selected=byId(request,owner,binding.connection());
        selected.disable(owner,binding.connection(),binding.version());
        return view(owner,selected.application());
    }

    @GetMapping("/threads/{id}")
    List<ActivityController.Record> threadActivity(HttpServletRequest request, @PathVariable UUID id) {
        String owner = access.requireWorkspace(request);
        mapper.ownedThread(owner, id).orElseThrow(ChannelInbox::missing);
        boolean configured = configured(owner,mapper.forThread(owner,id));
        return activity.records(owner, null, id, null, false, null, null, 30).stream()
                .map(row -> ActivityController.view(row, configured)).toList();
    }

    @PutMapping("/work/{work}/sources/{thread}")
    WorkView saveSource(HttpServletRequest request, @PathVariable UUID work, @PathVariable UUID thread,
                                          @RequestBody WatchChange change) {
        String owner = access.requireWorkspace(request);
        if (!configured(owner,mapper.forThread(owner,thread))) throw ChannelInbox.inactive();
        return channels.saveChannelSource(owner, work, thread, change.version(),
                change.replyScope() == null ? null : change.replyScope().strip());
    }

    @DeleteMapping("/work/{work}/sources/{thread}")
    WorkView removeSource(HttpServletRequest request, @PathVariable UUID work, @PathVariable UUID thread,
                                            @RequestParam long version) {
        return channels.removeChannelSource(access.requireWorkspace(request), work, thread, version);
    }

    @PostMapping("/threads/{id}/owner-link")
    ChannelInbox.Challenge link(HttpServletRequest request, @PathVariable UUID id) {
        String owner = access.requireWorkspace(request);
        if (!configured(owner,mapper.forThread(owner,id))) throw ChannelInbox.inactive();
        return inbox.beginLink(owner, id);
    }

    @PostMapping("/threads/{id}/owner-unlink")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unlink(HttpServletRequest request, @PathVariable UUID id) {
        inbox.unlink(access.requireWorkspace(request), id);
    }

    @PostMapping("/threads/{id}/scope")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void scope(HttpServletRequest request, @PathVariable UUID id, @RequestBody Text body) {
        String owner = access.requireWorkspace(request);
        if (body.text() == null || body.text().length() > 4000 || body.text().indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "回复范围最多 4000 字");
        }
        inbox.scope(owner, id, body.text().strip(), body.revision());
    }

    @PostMapping("/questions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void answer(HttpServletRequest request, @PathVariable UUID id, @RequestBody Answer body) {
        String owner = access.requireWorkspace(request);
        if (!configured(owner,mapper.forEvent(owner,id))) throw ChannelInbox.inactive();
        if (body.text()==null || body.text().isBlank() || body.text().length()>2000 || body.text().indexOf(0)>=0 || body.turn() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入不超过 2000 字的答复");
        }
        inbox.answer(owner, id, body.turn(), body.text().strip());
    }

    private boolean configured(String owner,java.util.Optional<ChannelMapper.Connection> binding) {
        return binding.filter(c -> endpoints.stream().anyMatch(e -> e.application().equals(c.application())
                && e.configuredFor(owner))).isPresent();
    }

    private ChannelEndpoint byId(HttpServletRequest request,String owner,UUID id) {
        var binding=mapper.connection(owner,id).orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,"连接已变化"));
        String app=request.getRequestURI().startsWith("/api/wechat") ? "wechat" : request.getParameter("app");
        if (app!=null && !app.equals(binding.application()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"账号和应用不匹配");
        return endpoints.stream().filter(e -> e.application().equals(binding.application())).findFirst().orElseThrow(ChannelInbox::inactive);
    }

    private ChannelEndpoint control(HttpServletRequest request,String owner,UUID id) {
        var endpoint=byId(request,owner,id);
        if (!endpoint.configuredFor(owner)) throw ChannelInbox.inactive();
        return endpoint;
    }

    record View(String application,String label,ChannelMapper.Replies replies,String account,ChannelMapper.Permissions permissions,List<ChannelMapper.Access> overrides,String status, boolean enabled, String directoryStatus, String ownerSubject, String questionMode, List<ThreadView> threads) {}
    record ThreadView(UUID id, String title, String kind, String guidance, long guidanceRevision, boolean ownerLinked) {}
    record WatchChange(long version, String replyScope) {}
    record Text(String text, Long revision) {}
    record Disable(UUID connection, long version) {}
    record Answer(UUID turn, String text) {}
}
