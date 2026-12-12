package com.linkmind.channel.wechat;

import com.linkmind.channel.ChannelInbox;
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
                     WechatChannel channel, WechatArchive archive, WechatDispatch dispatch, WechatClient client, ObjectMapper json) {
    enum Kind { REPLY, FORWARD, FAVORITE }
    record Reference(String id, String revision) {}
    record Command(UUID id, Kind kind, UUID target, List<Reference> messages, String text, boolean confirmed) {}
    record Result(String state, boolean partial) {}

    @PostMapping
    Result confirm(HttpServletRequest request, @PathVariable UUID source, @RequestBody Command command) {
        var account = account(request);
        var from = thread(account.ownerId(), source);
        if (!command.confirmed() || command.id() == null || command.kind() == null || command.target() == null
                || command.messages() == null || command.messages().isEmpty() || command.messages().size() > 100
                || command.kind() != Kind.FORWARD && (!source.equals(command.target()) || command.messages().size() != 1)
                || (command.kind() == Kind.REPLY ? !WechatMessage.valid(command.text(), 16384)
                    || ChannelInbox.linkCode(command.text().strip()) : command.text() != null)) throw invalid();
        var to = thread(account.ownerId(), command.target());
        var options = options(from, command);
        WechatDispatch.Request action;
        try {
            archive.verify(account);
            action = dispatch.prepare(account.accountId(), to.threadId(), to.kind(), command.text(), true, options);
            archive.verify(account);
        } catch (IllegalArgumentException | WechatClient.Unavailable changed) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请核对微信登录状态、原消息和目标会话。本次未提交。");
        }
        if (!access.active(account.ownerId()) || actions.claim(command.id(), account, source, command.target(), options.toString()) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "操作已提交或会话已变化，请核对原操作。");
        try {
            var response = client.submit(account.accountId(), action, command.id().toString());
            return finish(command.id(), dispatch.result(account.accountId(), to.threadId(), options, null, response));
        } catch (WechatClient.Unavailable e) {
            String state = Set.of(400, 403, 404, 410, 422).contains(e.status) ? "FAILED" : "UNKNOWN";
            return finish(command.id(), new WechatDispatch.Receipt(state, null, null, null));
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
            String path = "TEXT".equals(options.path("kind").asString()) ? "/sends" : "/forwards";
            var response = client.read(account.accountId(), path + "/by-idempotency-key?key=" + id);
            return finish(id, dispatch.result(account.accountId(), saved.target(), options, saved.sendId(), response));
        } catch (IllegalArgumentException | WechatClient.Unavailable failure) {
            return new Result("UNKNOWN", false);
        }
    }

    private Result finish(UUID id, WechatDispatch.Receipt receipt) {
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
        return channels.ownedThread(owner, id).filter(ChannelMapper.Thread::available).orElseThrow(ChannelInbox::missing);
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请确认消息和目标会话。");
    }
}
