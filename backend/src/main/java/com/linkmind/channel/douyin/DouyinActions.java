package com.linkmind.channel.douyin;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.*;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.session.Session;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/channel/douyin/threads/{source}/actions")
record DouyinActions(AccountAccess access, ConversationSchema schema, ChannelMapper channels, ManualActionMapper actions,
                     DouyinChannel channel, DouyinProcess child, DouyinDelivery delivery, ChannelControl controls, TransactionTemplate tx) {
    record Handoff(String action,long revision) {}
    record Panel(ChannelControl.Status status,List<UUID> unresolved,String sendBlock) {}
    record Command(UUID id,String kind,UUID target,String text,boolean confirmed,Long revision,List<String> mentions,List<UUID> reviewed) {}
    record Result(String state) {}

    private ChannelMapper.Connection route(HttpServletRequest request,UUID source) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        return channels.forThread(owner,source).filter(c->"douyin".equals(c.application()) && channel.configuredFor(owner))
                .orElseThrow(ChannelInbox::missing);
    }

    @GetMapping("/control")
    Panel panel(HttpServletRequest request,@PathVariable UUID source) {
        var c=route(request,source);
        return new Panel(controls.change(c.ownerId(),source,null,null),actions.unresolved(c.ownerId(),source),
                c.enabled() ? child.sendBlock() : "抖音收发未开启");
    }

    @PostMapping("/control")
    ChannelControl.Status change(HttpServletRequest request,@PathVariable UUID source,@RequestBody Handoff input) {
        if (input.action()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return controls.change(route(request,source).ownerId(),source,input.action(),input.revision());
    }

    @PostMapping
    Result send(HttpServletRequest request,@PathVariable UUID source,@RequestBody Command input) {
        var c=route(request,source);
        if (!input.confirmed() || !"TEXT".equals(input.kind()) || input.id()==null || !source.equals(input.target())
                || input.revision()==null || !Session.validText(input.text(),16000) || input.text().isBlank()
                || input.mentions()!=null && !input.mentions().isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var owner=c.ownerId();
        var target=channels.ownedThread(owner,source).filter(ChannelMapper.Thread::available)
                .filter(t->t.connectionId().equals(c.id())).orElseThrow(ChannelInbox::missing);
        if (!c.enabled() || !delivery.verify(c,target.threadId(),null))
            throw new ResponseStatusException(HttpStatus.CONFLICT,"抖音发送不可用，请核对渠道设置和目标会话。");
        var options=JsonNodeFactory.instance.objectNode().put("kind","TEXT");
        var hash=Session.digest(target.threadId()+"\n"+input.text());
        boolean claimed=Boolean.TRUE.equals(tx.execute(t->{
            var locked=channels.lockConnection(owner,c.id()).orElseThrow(ChannelInbox::missing);
            if (!locked.enabled() || locked.version()!=c.version() || !access.active(owner)
                    || !channel.configuredFor(owner) || actions.find(owner,source,input.id()).isPresent())
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            if (!controls.take(owner,source,input.revision(),input.reviewed(),options)) return false;
            if (actions.claim(input.id(),c,source,source,options.toString(),hash)!=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            return true;
        }));
        if (!claimed) throw new ResponseStatusException(HttpStatus.CONFLICT,"已接管，请先核对未决消息。");
        return finish(input.id(),delivery.submit(c,input.id(),target.threadId(),input.text(),null,
                ()->access.active(owner) && channels.control(source).filter(control->control.revision()==input.revision()+1
                        && control.expiresAt()!=null && control.expiresAt().isAfter(java.time.OffsetDateTime.now())).isPresent(),null));
    }

    @GetMapping("/{id}")
    Result check(HttpServletRequest request,@PathVariable UUID source,@PathVariable UUID id) {
        var c=route(request,source);
        var action=actions.find(c.ownerId(),source,id).orElseThrow(ChannelInbox::missing);
        if (!"UNKNOWN".equals(action.state()) && !"DISPATCHED".equals(action.state())) return new Result(action.state());
        return finish(id,delivery.submit(c,id,action.target(),null));
    }

    private Result finish(UUID id,DeliveryReceipt result) {
        actions.finish(id,result.state(),result.sendId(),result.serverId(),result.evidence());
        return new Result(result.state());
    }
}
