package com.linkmind.channel;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ChannelControl.Handoff;
import com.linkmind.channel.ChannelControl.Panel;
import com.linkmind.Sha256;
import com.linkmind.media.MediaFormat;
import com.linkmind.media.MediaMapper.Artifact;
import org.springframework.web.multipart.MultipartFile;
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
@RequestMapping("/api/channel/{app}/threads/{source}/actions")
record ChannelManualActions(AccountAccess access, ConversationSchema schema, ChannelMapper channels, ManualActionMapper actions,
                     List<ChannelEndpoint> endpoints, ChannelControl controls, TransactionTemplate tx) {
    record Command(UUID id,String kind,UUID target,String text,boolean confirmed,Long revision,List<String> mentions,List<UUID> reviewed) {}
    record Result(String state) {}

    private ChannelEndpoint endpoint(String app) {
        return endpoints.stream().filter(e->e.application().equals(app) && e.manualDelivery()!=null)
                .findFirst().orElseThrow(ChannelInbox::missing);
    }

    private ChannelMapper.Connection route(HttpServletRequest request,String app,UUID source) {
        String owner=access.requireOwner(request);
        schema.ensureReady();
        return channels.forThread(owner,source).filter(c->app.equals(c.application()) && endpoint(app).configuredFor(owner))
                .orElseThrow(ChannelInbox::missing);
    }

    @GetMapping("/control")
    Panel panel(HttpServletRequest request,@PathVariable String app,@PathVariable UUID source) {
        var c=route(request,app,source);
        var delivery=endpoint(app).manualDelivery();
        var block=c.enabled() ? delivery.block() : c.label()+"收发未开启";
        return new Panel(controls.change(c.ownerId(),source,null,null),actions.unresolved(c.ownerId(),source),
                c.label(),delivery.limit(),block==null?delivery.fileLimit(c):0,block);
    }

    @PostMapping("/control")
    ChannelControl.Status change(HttpServletRequest request,@PathVariable String app,@PathVariable UUID source,@RequestBody Handoff input) {
        if (input.action()==null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return controls.change(route(request,app,source).ownerId(),source,input.action(),input.revision());
    }

    @PostMapping
    Result send(HttpServletRequest request,@PathVariable String app,@PathVariable UUID source,@RequestBody Command input) {
        var c=route(request,app,source);
        var delivery=endpoint(app).manualDelivery();
        if (!input.confirmed() || !"TEXT".equals(input.kind()) || input.id()==null || !source.equals(input.target())
                || input.revision()==null || !Session.validText(input.text(),delivery.limit()) || input.text().isBlank()
                || input.mentions()!=null && !input.mentions().isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return dispatch(c,source,input.id(),input.revision(),input.reviewed(),input.text(),null);
    }

    @PostMapping("/file")
    Result file(HttpServletRequest request,@PathVariable String app,@PathVariable UUID source,@RequestParam MultipartFile file,
                @RequestParam UUID id,@RequestParam long revision,@RequestParam boolean confirmed,
                @RequestParam(required=false) List<UUID> reviewed) throws java.io.IOException {
        var c=route(request,app,source);
        String name=file.getOriginalFilename();
        if (!confirmed || file.isEmpty() || file.getSize()>endpoint(app).manualDelivery().fileLimit(c)
                || !ChannelEndpoint.Attachment.validName(name)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"请检查附件名称、大小和渠道支持");
        var bytes=file.getBytes();
        String kind=MediaFormat.kind(bytes,"","");
        var attachment=new Artifact(name,kind.isBlank()?"file":kind,bytes);
        return dispatch(c,source,id,revision,reviewed,null,attachment);
    }

    private Result dispatch(ChannelMapper.Connection c,UUID source,UUID id,long revision,List<UUID> reviewed,
                            String text,Artifact file) {
        var owner=c.ownerId();
        var endpoint=endpoint(c.application());
        var delivery=endpoint.manualDelivery();
        var target=channels.ownedThread(owner,source).filter(ChannelMapper.Thread::available)
                .filter(t->t.connectionId().equals(c.id())).orElseThrow(ChannelInbox::missing);
        if (!c.enabled() || !delivery.available(c,target.threadId()))
            throw new ResponseStatusException(HttpStatus.CONFLICT,c.label()+"发送不可用，请核对渠道设置和目标会话。");
        var options=JsonNodeFactory.instance.objectNode().put("kind",file==null?"TEXT":"FILE");
        if (file!=null) options.put("sha256",Sha256.hex(file.payload()));
        var hash=Session.digest(target.threadId()+"\n"+(file==null?text:file.name()+"\n"+options.path("sha256").asString()));
        boolean claimed=Boolean.TRUE.equals(tx.execute(t->{
            var locked=channels.lockConnection(owner,c.id()).orElseThrow(ChannelInbox::missing);
            if (!locked.enabled() || locked.version()!=c.version() || !access.active(owner)
                    || !endpoint.configuredFor(owner) || actions.find(owner,source,id).isPresent())
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            if (!controls.take(owner,source,revision,reviewed,options)) return false;
            if (actions.claim(id,c,source,source,options.toString(),hash)!=1)
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            return true;
        }));
        if (!claimed) throw new ResponseStatusException(HttpStatus.CONFLICT,"已接管，请先核对未决消息。");
        java.util.function.BooleanSupplier current=()->access.active(owner) && endpoint.configuredFor(owner)
                && channels.control(source).filter(control->control.revision()==revision+1
                    && control.expiresAt()!=null && control.expiresAt().isAfter(java.time.OffsetDateTime.now())).isPresent();
        return finish(id,file==null ? delivery.sendText(c,id,target.threadId(),text,current)
                : delivery.sendFile(c,id,target.threadId(),file,current));
    }

    @GetMapping("/{id}")
    Result check(HttpServletRequest request,@PathVariable String app,@PathVariable UUID source,@PathVariable UUID id) {
        var c=route(request,app,source);
        var action=actions.find(c.ownerId(),source,id).orElseThrow(ChannelInbox::missing);
        if (!"UNKNOWN".equals(action.state()) && !"DISPATCHED".equals(action.state())) return new Result(action.state());
        return finish(id,endpoint(app).manualDelivery().sendText(c,id,action.target(),null,()->false));
    }

    private Result finish(UUID id,DeliveryReceipt result) {
        actions.finish(id,result.state(),result.sendId(),result.serverId(),result.evidence());
        return new Result(result.state());
    }
}
