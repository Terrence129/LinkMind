package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelControl;
import com.linkmind.conversation.session.Session;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import static com.linkmind.channel.wechat.WechatMessage.field;
import static com.linkmind.channel.wechat.WechatClient.segment;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ManualActionMapper;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** The signed-in owner's explicit gesture. Agent calls go through NoticeService and its grant checks. */
@RestController
@RequestMapping("/api/wechat/threads/{source}/actions")
record WechatActions(AccountAccess access, ConversationSchema schema, ChannelMapper channels, ManualActionMapper actions,
                     WechatChannel channel, WechatArchive archive, WechatDispatch dispatch, WechatClient client, ObjectMapper json,ChannelControl controls,TransactionTemplate tx) {
    enum Kind { REPLY, FORWARD, FAVORITE, TEXT }
    record Reference(String id, String revision) {}
    record Command(UUID id, Kind kind, UUID target, List<Reference> messages, String text, boolean confirmed,Long revision, List<String> mentions,List<UUID> reviewed) {}
    record Result(String state, boolean partial) {}

    record Handoff(String action,long revision) {}
    record Panel(ChannelControl.Status status,List<UUID> unresolved) {}

    @GetMapping("/control")
    Panel panel(HttpServletRequest request,@PathVariable UUID source) {
        var c=account(request);
        return new Panel(controls.change(c.ownerId(),source,null,null),actions.unresolved(c.ownerId(),source));
    }

    @PostMapping("/control")
    ChannelControl.Status handoff(HttpServletRequest request,@PathVariable UUID source,@RequestBody Handoff input) {
        if (input.action()==null) throw invalid();
        var c=account(request);
        return controls.change(c.ownerId(),source,input.action(),input.revision());
    }

    record Member(String id,String name) {}
    record Members(List<Member> members,String cursor) {}
    @GetMapping("/members")
    Members members(HttpServletRequest request,@PathVariable UUID source,@RequestParam(required=false) String cursor) {
        var c=account(request);
        var group=thread(c.ownerId(),source);
        if (!"group".equals(group.kind()) || cursor!=null && cursor.length()>8192) throw invalid();
        archive.verify(c);
        var page=client.read(c.accountId(),"/groups/"+segment(group.threadId())+"/members?limit=200"+
                (cursor==null?"":"&cursor="+segment(cursor)));
        var list=new java.util.ArrayList<Member>();
        for (var member:page.path("items")) {
            var id=field(member,"id");
            if (!id.isBlank() && !id.equals(c.ownUsername())) list.add(new Member(id,field(member,"mentionName").isBlank()?field(member,"displayName"):field(member,"mentionName")));
        }
        archive.verify(c);
        return new Members(list,field(page,"nextCursor"));
    }

    @GetMapping("/voice")
    org.springframework.http.ResponseEntity<?> voice(HttpServletRequest request, @PathVariable UUID source,
            @RequestParam String message, @RequestParam String revision, @RequestParam(defaultValue="false") boolean info) {
        var c = account(request);
        var target = thread(c.ownerId(), source);
        if (!c.id().equals(target.connectionId())) throw ChannelInbox.missing();
        try {
            var body = archive.voice(c, target.threadId(), message, revision, info);
            if (!target.equals(thread(c.ownerId(), source))) throw ChannelInbox.missing();
            return org.springframework.http.ResponseEntity.ok().header("Cache-Control","private, no-store")
                    .header("X-Content-Type-Options","nosniff")
                    .header("Content-Type", info ? "application/json" : "audio/wav").body(body);
        } catch (IllegalArgumentException | WechatClient.Unavailable unavailable) {
            throw ChannelInbox.missing();
        }
    }

    @GetMapping("/attachment")
    org.springframework.http.ResponseEntity<byte[]> attachment(HttpServletRequest request,@PathVariable UUID source,
            @RequestParam String message,@RequestParam String revision,
            @RequestParam(defaultValue="false") boolean preview) {
        var c=account(request);
        var target=thread(c.ownerId(),source);
        if (!c.id().equals(target.connectionId())) throw ChannelInbox.missing();
        try {
            archive.verify(c);
            String id=c.accountId();
            var row=archive.original(id,target.threadId(),message);
            if (!WechatArchive.actions(row).contains("attachment") || !WechatArchive.fingerprint(row).equals(revision))
                throw ChannelInbox.missing();
            String kind=row.path("type").asInt(0)==3?"image":"file";
            for (var asset:client.read(id,"/messages/"+segment(message)+"/media").path("items")) {
                if (!id.equals(field(asset,"accountId")) || !message.equals(field(asset,"messageId"))
                        || !kind.equals(field(asset,"kind")) || !"available".equals(field(asset,"state"))
                        || !WechatMessage.valid(field(asset,"id"),8192)) continue;
                String mime=field(asset,"contentType");
                if (preview && (!"image".equals(kind) || !java.util.Set.of("image/png","image/jpeg","image/gif","image/webp").contains(mime)))
                    continue;
                byte[] bytes=client.attachment(id,asset);
                archive.verify(c);
                if (!revision.equals(WechatArchive.fingerprint(archive.original(id,target.threadId(),message)))
                        || !target.connectionId().equals(thread(c.ownerId(),source).connectionId())) break;
                // Never serve a sender-controlled name or active content on the application origin.
                var response=org.springframework.http.ResponseEntity.ok().header("Cache-Control","private, no-store")
                        .header("X-Content-Type-Options","nosniff");
                if (preview) return response.header("Content-Type",mime).header("Content-Security-Policy","default-src 'none'; sandbox").body(bytes);
                return response.header("Content-Type","application/octet-stream")
                        .header("Content-Disposition","attachment; filename=wechat-attachment.bin").body(bytes);
            }
        } catch (IllegalArgumentException | WechatClient.Unavailable invalid) { throw ChannelInbox.missing(); }
        throw ChannelInbox.missing();
    }

    @PostMapping("/file")
    Result media(HttpServletRequest request,@PathVariable UUID source,@RequestParam UUID id,
                 @RequestParam long revision,@RequestParam boolean confirmed,@RequestParam(required=false) List<UUID> reviewed,@RequestParam MultipartFile file) {
        var account=account(request);
        var target=thread(account.ownerId(),source);
        String name=file.getOriginalFilename();
        if (!confirmed || name==null || name.isBlank() || name.length()>240 || name.equals(".") || name.equals("..")
                || name.chars().anyMatch(ch->Character.isISOControl(ch) || ch=='/' || ch=='\\' || ch=='"')
                || file.isEmpty() || file.getSize()>25*1024*1024) throw invalid();
        if (actions.find(account.ownerId(),source,id).isPresent()
                || controls.change(account.ownerId(),source,null,null).control().revision()!=revision) throw conflict();
        archive.verify(account);
        String type=Set.of("image/jpeg","image/png","image/webp").contains(java.util.Objects.toString(file.getContentType(),""))
                ? file.getContentType():"application/octet-stream";
        JsonNode upload;
        try { upload=client.upload(account.accountId(),name,type,file); }
        catch (WechatClient.Unavailable unavailable) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,"附件上传未确认，没有提交发送。请核对后重试。");
        }
        var options=json.createObjectNode().put("kind",type.startsWith("image/")?"IMAGE":"FILE")
                .put("sourceId",field(upload,"id")).put("sha256",field(upload,"sha256"));
        return send(account,source,target,id,revision,null,options,reviewed);
    }

    @PostMapping
    Result confirm(HttpServletRequest request, @PathVariable UUID source, @RequestBody Command command) {
        var account = account(request);
        var from = thread(account.ownerId(), source);
        if (command.kind()==Kind.TEXT) {
            if (!command.confirmed() || command.id()==null || !source.equals(command.target())
                    || !WechatMessage.valid(command.text(),16384) || command.text().isBlank()) throw invalid();
            var options=json.createObjectNode().put("kind","TEXT");
            if (command.mentions()!=null && !command.mentions().isEmpty()) {
                if (command.mentions().size()>20 || command.mentions().stream().anyMatch(id->
                        !WechatMessage.valid(id,512) || id.equals("*") || id.equals(account.ownUsername()))
                        || new HashSet<>(command.mentions()).size()!=command.mentions().size()) throw invalid();
                options.set("mentions",json.valueToTree(command.mentions()));
            }
            return send(account,source,from,command.id(),command.revision(),command.text(),options,command.reviewed());
        }
        if (!command.confirmed() || command.id() == null || command.kind() == null || command.target() == null
                || command.messages() == null || command.messages().isEmpty() || command.messages().size() > 100
                || command.kind() != Kind.FORWARD && (!source.equals(command.target()) || command.messages().size() != 1)
                || (command.kind() == Kind.REPLY ? !WechatMessage.valid(command.text(), 16384)
                    || ChannelInbox.linkCode(command.text().strip()) : command.text() != null)) throw invalid();
        var to = thread(account.ownerId(), command.target());
        return send(account,source,to,command.id(),command.revision(),command.text(),options(from,command),command.reviewed());
    }

    private Result send(ChannelMapper.Connection account,UUID source,ChannelMapper.Thread to,UUID id,Long revision,String text,JsonNode options,List<UUID> reviewed) {
        boolean favorite="FAVORITE".equals(field(options,"kind"));
        if (!favorite && revision==null) throw invalid();
        WechatDispatch.Request action;
        try {
            archive.verify(account);
            action = dispatch.prepare(account.accountId(), to.threadId(), to.kind(), text, !options.has("mentions"), options);
            archive.verify(account);
        } catch (IllegalArgumentException | WechatClient.Unavailable changed) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请核对微信登录状态、原消息和目标会话。本次未提交。");
        }
        var owner=account.ownerId();
        String hash=Session.digest(action.path()+"\n"+action.body());
        boolean won=Boolean.TRUE.equals(tx.execute(t->{
            var current=channels.lockConnection(owner,account.id()).orElseThrow(ChannelInbox::missing);
            if (current.version()!=account.version() || !access.active(owner) || !channel.configuredFor(owner)
                    || actions.find(owner,source,id).isPresent()) throw conflict();
            if (!favorite) {
                var state=controls.change(owner,to.conversationId(),null,null);
                var next=controls.change(owner,to.conversationId(),state.control().expiresAt()==null?"TAKE":"EXTEND",revision);
                if (!next.uncertain().isEmpty()) {
                    var ids=next.uncertain().stream().map(ChannelMapper.PendingSend::id).toList();
                    if (state.control().expiresAt()==null || !ids.equals(reviewed)) return false;
                    ((tools.jackson.databind.node.ObjectNode)options).set("reviewed",json.valueToTree(ids));
                }
            }
            if (actions.claim(id,account,source,to.conversationId(),options.toString(),hash)!=1) throw conflict();
            return true;
        }));
        if (!won) throw new ResponseStatusException(HttpStatus.CONFLICT,"已接管。助手有发送结果待核对，先保留草稿。");
        try {
            var response = client.submit(account.accountId(), action, id.toString());
            return finish(id, dispatch.result(account.accountId(), to.threadId(), options, null, response));
        } catch (WechatClient.Unavailable e) {
            String state = Set.of(400, 403, 404, 410, 422).contains(e.status) ? "FAILED" : "UNKNOWN";
            return finish(id, new DeliveryReceipt(state, null, null, null));
        }
    }

    private JsonNode options(ChannelMapper.Thread source, Command command) {
        var options = json.createObjectNode();
        var seen = new HashSet<String>();
        for (var ref : command.messages()) {
            if (ref == null || !WechatMessage.valid(ref.id(), 8192) || !seen.add(ref.id())
                    || ref.revision() == null || ref.revision().length() != 64) throw invalid();
            if (command.kind() == Kind.REPLY) {
                return options.put("kind", "TEXT").put("replyTo", ref.id())
                        .put("manual", "reply").put("fingerprint", ref.revision());
            }
            options.withArray("sources").addObject().put("id", ref.id()).put("fingerprint", ref.revision())
                    .put("manual", command.kind().name().toLowerCase(Locale.ROOT));
        }
        return options.put("kind", command.kind().name()).put("sourceThread", source.threadId());
    }

    @GetMapping("/{id}")
    Result status(HttpServletRequest request, @PathVariable UUID source, @PathVariable UUID id) {
        var account = account(request);
        var saved = actions.find(account.ownerId(), source, id).orElseThrow(ChannelInbox::missing);
        var options = json.readTree(saved.composition());
        if (!Set.of("DISPATCHED", "UNKNOWN").contains(saved.state())
                || saved.evidence() != null && json.readTree(saved.evidence()).path("partial").asBoolean(false))
            return result(saved.state(), saved.evidence());
        if ("FAVORITE".equals(options.path("kind").asString())) return new Result("UNKNOWN", false);
        try {
            archive.verify(account);
            String path = "FORWARD".equals(options.path("kind").asString()) ? "/forwards" : "/sends";
            var response = client.read(account.accountId(), path + "/by-idempotency-key?key=" + id);
            return finish(id, dispatch.result(account.accountId(), saved.target(), options, saved.sendId(), response));
        } catch (IllegalArgumentException | WechatClient.Unavailable failure) {
            return new Result("UNKNOWN", false);
        }
    }

    private Result finish(UUID id, DeliveryReceipt receipt) {
        actions.finish(id, receipt.state(), receipt.sendId(), receipt.serverId(), receipt.evidence());
        return result(receipt.state(), receipt.evidence());
    }

    private Result result(String state, String evidence) {
        return new Result(state, evidence != null && json.readTree(evidence).path("partial").asBoolean(false));
    }

    private ChannelMapper.Connection account(HttpServletRequest request) {
        String owner = access.requireOwner(request);
        if (!channel.configuredFor(owner)) throw ChannelInbox.missing();
        schema.ensureReady();
        return channels.application(owner,"wechat").filter(c -> "wechat".equals(c.application())).orElseThrow(ChannelInbox::missing);
    }

    private ChannelMapper.Thread thread(String owner, UUID id) {
        channels.forThread(owner,id).filter(c->"wechat".equals(c.application()) && c.accountId().equals(client.account()))
                .orElseThrow(ChannelInbox::missing);
        return channels.ownedThread(owner, id).filter(ChannelMapper.Thread::available).orElseThrow(ChannelInbox::missing);
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"操作已提交或会话已变化，请核对原操作。");
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请确认消息和目标会话。");
    }
}
