package com.linkmind.channel;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelCatalog.Choice;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/wechat")
class WechatController {
    private final LocalAccess access;
    private final WechatChannel channel;
    private final WechatMapper mapper;
    private final WechatInbox inbox;
    private final WechatDirectory directory;
    private final ConversationSchema schema;

    WechatController(LocalAccess access, WechatChannel channel, WechatMapper mapper, WechatInbox inbox, WechatDirectory directory, ConversationSchema schema) {
        this.access = access;
        this.channel = channel;
        this.mapper = mapper;
        this.inbox = inbox;
        this.directory = directory;
        this.schema = schema;
    }

    @GetMapping
    View view(HttpServletRequest request) {
        String owner = owner(request);
        String directoryStatus = directory.refresh(owner);
        String linked = mapper.ownerLink(owner).map(WechatMapper.OwnerLink::threadId).orElse(null);
        return new View(channel.status(owner), mapper.connection(owner).map(WechatMapper.Connection::enabled).orElse(false),
                directoryStatus, mapper.threads(owner).stream().map(thread -> new ThreadView(thread.conversationId(),
                        thread.title(), thread.kind(), thread.guidance(), thread.threadId().equals(linked))).toList());
    }

    @PostMapping("/enable")
    View enable(HttpServletRequest request, @RequestBody Choice choice) {
        channel.enable(owner(request), choice);
        return view(request);
    }

    @PostMapping("/disable")
    View disable(HttpServletRequest request) {
        channel.disable(owner(request));
        return view(request);
    }

    @GetMapping("/threads/{id}")
    List<Activity> activity(HttpServletRequest request, @PathVariable UUID id) {
        String owner = owner(request);
        var thread = mapper.ownedThread(owner, id).orElseThrow(WechatInbox::missing);
        var connection = mapper.connection(owner).orElseThrow(WechatInbox::missing);
        return mapper.activity(owner, thread.threadId()).stream().map(item -> new Activity(
                item.id(), item.turnId(), item.text(), item.decision(), item.decisionText(), item.sendState(),
                mapper.turnState(item.turnId()), channel.configuredFor(owner) && connection.enabled()
                        && connection.version() == item.grantVersion() && "ASK".equals(item.decision()))).toList();
    }

    @PostMapping("/threads/{id}/owner-link")
    WechatInbox.Challenge link(HttpServletRequest request, @PathVariable UUID id) {
        String owner = owner(request);
        if (!channel.configuredFor(owner)) throw WechatInbox.inactive();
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
        channel.scope(owner, id, body.text().strip());
    }

    @PostMapping("/questions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void answer(HttpServletRequest request, @PathVariable UUID id, @RequestBody Answer body) {
        String owner = owner(request);
        if (!channel.configuredFor(owner)) throw WechatInbox.inactive();
        if (!WechatMessage.valid(body.text(), 2000) || body.turn() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入不超过 2000 字的答复");
        }
        inbox.answer(owner, id, body.turn(), body.text().strip());
    }

    private String owner(HttpServletRequest request) {
        String owner = access.requireOwner(request);
        try {
            schema.ensureReady();
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "微信存储暂不可用");
        }
        return owner;
    }

    record View(String status, boolean enabled, String directoryStatus, List<ThreadView> threads) {}
    record ThreadView(UUID id, String title, String kind, String guidance, boolean ownerLinked) {}
    record Activity(UUID id, UUID turn, String text, String decision, String decisionText, String sendState,
                    String turnState, boolean canAnswer) {}
    record Text(String text) {}
    record Answer(UUID turn, String text) {}
}
