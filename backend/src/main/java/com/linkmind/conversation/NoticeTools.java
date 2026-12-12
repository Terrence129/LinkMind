package com.linkmind.conversation;

import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.channel.WechatMapper;
import com.linkmind.conversation.ConversationStore.Work;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

@Component
public final class NoticeTools implements LocalReadTool {
    public static final String PROPOSE = "propose_wechat_notice";
    private final NoticeMapper notices;
    private final WechatMapper wechat;
    private final WorkMapper works;
    private final ObjectMapper json;
    private final Definition directory;
    private final Definition propose;

    NoticeTools(NoticeMapper notices, WechatMapper wechat, WorkMapper works, ObjectMapper json) {
        this.notices = notices;
        this.wechat = wechat;
        this.works = works;
        this.json = json;
        directory = new Definition("find_wechat_groups",
                "Find eligible group targets by title and check recent notice results. Empty query browses. Disambiguate names before proposing.",
                json.readTree("""
                    {"type":"object","properties":{"query":{"type":"string"},"offset":{"type":"integer","minimum":0}},
                     "required":["query","offset"],"additionalProperties":false}
                    """), 1);
        propose = new Definition(PROPOSE, """
                Propose a one-off task for the selected group's own assistant to carry out in its local context.
                Include only facts and constraints intended for this audience. Never copy private reasons.
                SEND asks for local phrasing, EXACT supplies the user's literal text, DRAFT and ASSESS cannot send.
                The owner reviews the target, mode and public material in the main chat before transfer.
                REVIEW does not mean sent. A worker can wait for the result using the notice ID as event key.
                """, json.readTree("""
                    {"type":"object","properties":{"target":{"type":"string"},"mode":{"type":"string","enum":["SEND","EXACT","DRAFT","ASSESS"]},
                    "material":{"type":"string","maxLength":2000}},"required":["target","mode","material"],"additionalProperties":false}
                    """), 1);
    }

    public Definition definition() { return directory; }

    @org.springframework.context.annotation.Bean
    LocalTool noticeProposal() {
        return new LocalTool() {
            public Definition definition() { return propose; }
            public boolean available(Scope scope) { return NoticeTools.this.available(scope); }
            public void lockResource(String owner) { wechat.lockConnection(owner); }
            public Outcome execute(Scope scope, Work work, int step, UUID id, JsonNode args) {
                return propose(work, step, id, args);
            }
        };
    }

    public boolean available(Scope scope) {
        return ("MAIN".equals(scope.entry()) || "WORKER".equals(scope.entry()))
                && wechat.connection(scope.owner()).filter(WechatMapper.Connection::enabled).isPresent();
    }

    private Optional<WechatMapper.Watch> grant(WorkMapper.Item item, UUID target) {
        return wechat.watch(target).filter(s -> item.id().equals(s.workId()) && s.replyScope() != null);
    }

    public Optional<JsonNode> read(Scope scope, JsonNode args) {
        var offset = args.path("offset");
        if (!args.isObject() || args.size()!=2 || !args.path("query").isString() || !offset.isIntegralNumber()
                || !offset.canConvertToInt() || offset.asInt()<0 || args.path("query").asString().length()>200) return Optional.empty();
        var worker = works.worker(scope.conversationId());
        var query = args.path("query").asString().toLowerCase(Locale.ROOT);
        var groups = wechat.threads(scope.owner()).stream().filter(h -> "group".equals(h.kind())
                && h.title().toLowerCase(Locale.ROOT).contains(query))
                .filter(h -> worker.isEmpty() || grant(worker.get(),h.conversationId()).isPresent())
                .skip(offset.asInt()).limit(13).toList();
        var result = json.createObjectNode();
        var targets = result.putArray("groups");
        groups.stream().limit(12).forEach(h -> targets.addObject().put("target", h.conversationId().toString()).put("title", h.title()));
        if (groups.size()>12) result.put("nextOffset",offset.asLong()+12);
        var recent = result.putArray("notices");
        notices.list(scope.owner(),worker.map(WorkMapper.Item::mainId).orElse(scope.conversationId())).stream()
                .filter(n -> n.title().toLowerCase(Locale.ROOT).contains(query))
                .filter(n -> worker.isEmpty() || (worker.get().id().equals(n.workId()) && grant(worker.get(),n.target()).isPresent()))
                .limit(6).forEach(n -> recent.addObject().put("id",n.id().toString()).put("title",n.title())
                        .put("mode",n.mode()).put("state",n.state()).put("result",n.output()).put("serverId",n.serverId()));
        return Optional.of(result);
    }

    Outcome propose(Work work, int step, UUID id, JsonNode args) {
        UUID target;
        try { target = UUID.fromString(args.path("target").asString("")); }
        catch (IllegalArgumentException invalid) { return new Outcome("SKIPPED","TOOL_ARGUMENTS",null); }
        String mode = args.path("mode").asString("");
        String material = args.path("material").asString(null);
        var origin = works.origin(work.turnId(),step);
        if (origin.isEmpty() || !args.isObject() || args.size()!=3 || !args.path("material").isString()
                || !WorkTools.text(material,2000) || !Set.of("SEND","EXACT","DRAFT","ASSESS").contains(mode))
            return new Outcome("SKIPPED","TOOL_ARGUMENTS",null);
        var worker = works.worker(work.conversationId());
        var watch = worker.flatMap(w -> grant(w,target));
        if (worker.isPresent() && watch.isEmpty()) return new Outcome("SKIPPED","WORK_ACCESS_CHANGED",null);
        int created = notices.propose(id,work.owner(),worker.map(WorkMapper.Item::mainId).orElse(work.conversationId()),
                work.turnId(),origin.get(),worker.map(WorkMapper.Item::id).orElse(null),
                watch.map(WechatMapper.Watch::id).orElse(null),target,mode,material);
        return created == 0 ? new Outcome("SKIPPED","TARGET_UNAVAILABLE_OR_NOTICE_PENDING",null)
                : new Outcome("SUCCEEDED",null,json.createObjectNode().put("noticeId",id.toString()).put("state","REVIEW"));
    }
}
