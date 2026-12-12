package com.linkmind.conversation.notice;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.conversation.tool.LocalTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

@Component
public final class NoticeTools implements LocalReadTool {
    public static final String PROPOSE = "propose_message";
    private final NoticeMapper notices;
    private final ChannelMapper channel;
    private final ChannelTools capabilities;
    private final WorkAccess works;
    private final ObjectMapper json;
    private final Definition directory;
    public static final String ACTION = "propose_channel_action";
    private final Definition action;
    private final Definition propose;

    NoticeTools(NoticeMapper notices, ChannelMapper channel, WorkAccess works, ObjectMapper json, ChannelTools capabilities) {
        this.notices = notices;
        this.channel = channel;
        this.works = works;
        this.json = json;
        this.capabilities=capabilities;
        directory = new Definition("find_conversations",
                "Find available contacts and groups by display name and check recent notice results. Empty query browses. Disambiguate names before proposing.",
                json.readTree("""
                    {"type":"object","properties":{"query":{"type":"string"},"offset":{"type":"integer","minimum":0}},
                     "required":["query","offset"],"additionalProperties":false}
                    """), 1);
        propose = new Definition(PROPOSE, """
                Use target UUID from find_conversations to delegate a direct or group message to its own conversation.
                replyTo is a native message id from read_channel in that thread this turn, or null. mentions is an array
                of verified group member ids (["*"] for everyone, [] for none). Native mentions are added by the adapter.
                review=true asks the owner to approve before delivery. Use DRAFT for draft-only, not a pending send.
                Include only facts and constraints intended for this audience. Never copy private reasons.
                SEND asks for local phrasing, EXACT supplies the user's literal text, DRAFT and ASSESS cannot send.
                The server decides whether a standing grant covers this. Do not present a proposal as a delivery.
                REVIEW does not mean sent. A worker can wait for the result using the notice ID as event key.
                """, json.readTree("""
                    {"type":"object","properties":{"target":{"type":"string"},"mode":{"type":"string","enum":["SEND","EXACT","DRAFT","ASSESS"]},
                    "material":{"type":"string","maxLength":2000},"replyTo":{"type":["string","null"]},
                    "mentions":{"type":"array","items":{"type":"string"}},"review":{"type":"boolean"}},
                    "required":["target","mode","material","replyTo","mentions","review"],"additionalProperties":false}
                    """), 2);
        action = new Definition(ACTION, """
                Request owner review of a non-text operation on a target from find_conversations. Never executes without review.
                FORWARD or COMBINE: sourceThread and ordered messageIds previously read this turn. RECALL: one own outgoing message.
                MARK_READ: value is the observed readStateVersion. SHARE: value is a public URL, title is the title.
                CONTACT: contact ID. IMAGE, VOICE, FILE and VIDEO: value is an attachment ID from an owner upload.
                STICKER: saved sticker ID. Use null and [] for unused fields. Never generate references or use paths.
                """,json.readTree("""
                    {"type":"object","additionalProperties":false,"properties":{"target":{"type":"string"},
                    "kind":{"type":"string","enum":["FORWARD","COMBINE","RECALL","MARK_READ","SHARE","CONTACT","IMAGE","VOICE","FILE","VIDEO","STICKER"]},
                    "sourceThread":{"type":["string","null"]},"messageIds":{"type":"array","items":{"type":"string"}},
                    "value":{"type":["string","null"]},"title":{"type":["string","null"]}},
                    "required":["target","kind","sourceThread","messageIds","value","title"]}
                    """), 1);
    }

    public Definition definition() { return directory; }

    @org.springframework.context.annotation.Bean
    LocalTool noticeProposal() { return proposal(false); }

    @org.springframework.context.annotation.Bean
    LocalTool channelAction() { return proposal(true); }

    private LocalTool proposal(boolean operation) {
        return new LocalTool() {
            public Definition definition() { return operation ? action : propose; }
            public boolean available(Scope scope) {
                return NoticeTools.this.available(scope) && (!operation || "MAIN".equals(scope.entry()))
                        && channel.connection(scope.owner()).filter(c -> operation ? capabilities.hasActions(c.application())
                            : capabilities.supports(c.application(),"TEXT")).isPresent()
                        && channel.permissions(scope.owner()).filter(ChannelMapper.Permissions::canInitiate).isPresent();
            }
            public void lockResource(String owner) { channel.lockConnection(owner); }
            public Outcome execute(Scope scope, Turn work, int step, UUID id, JsonNode args) {
                return propose(work, step, id, args, operation);
            }
        };
    }

    public boolean available(Scope scope) {
        return ("MAIN".equals(scope.entry()) || "WORKER".equals(scope.entry()))
                && channel.connection(scope.owner()).filter(c -> c.enabled() && (capabilities.supports(c.application(),"TEXT")
                    || capabilities.hasActions(c.application()) || channel.permissions(scope.owner()).filter(ChannelMapper.Permissions::archiveRead).isPresent()
                    || channel.overrides(scope.owner()).stream().anyMatch(ChannelMapper.Access::history))).isPresent();
    }

    private Optional<ChannelMapper.Watch> grant(WorkAccess.Item item, UUID target) {
        return channel.watch(target,item.id()).filter(s -> item.id().equals(s.workId()) && s.replyScope() != null);
    }

    public Optional<JsonNode> read(Scope scope, JsonNode args) {
        var offset = args.path("offset");
        if (!args.isObject() || args.size()!=2 || !args.path("query").isString() || !offset.isIntegralNumber()
                || !offset.canConvertToInt() || offset.asInt()<0 || args.path("query").asString().length()>200) return Optional.empty();
        var worker = works.worker(scope.conversationId());
        var query = args.path("query").asString().toLowerCase(Locale.ROOT);
        var paired=channel.ownerLink(scope.owner()).map(ChannelMapper.OwnerLink::threadId);
        var grants=channel.permissions(scope.owner()).orElseThrow();
        var scoped=channel.overrides(scope.owner()).stream().filter(ChannelMapper.Access::history)
                .map(ChannelMapper.Access::id).collect(java.util.stream.Collectors.toSet());
        var groups = channel.threads(scope.owner()).stream()
                .filter(h -> grants.canInitiate() || grants.archiveRead() || scoped.contains(h.conversationId()))
                .filter(h -> paired.filter(h.threadId()::equals).isEmpty()
                && h.title().toLowerCase(Locale.ROOT).contains(query))
                .filter(h -> worker.isEmpty() || channel.watch(h.conversationId(),worker.get().id()).isPresent())
                .skip(offset.asInt()).limit(13).toList();
        var result = json.createObjectNode();
        result.put("application",channel.connection(scope.owner()).orElseThrow().label())
                .put("directTextEnabled",worker.isEmpty() && grants.directSend() && !channel.privateContinuation(scope.turn().turnId()))
                .put("accountHistory",worker.isEmpty() && grants.archiveRead());
        var targets = result.putArray("conversations");
        groups.stream().limit(12).forEach(h -> targets.addObject().put("target", h.conversationId().toString()).put("title", h.title()).put("kind",h.kind()).put("threadId",h.threadId()));
        if (groups.size()>12) result.put("nextOffset",offset.asLong()+12);
        var recent = result.putArray("notices");
        notices.list(scope.owner(),worker.map(WorkAccess.Item::mainId).orElse(scope.conversationId())).stream()
                .filter(n -> n.title().toLowerCase(Locale.ROOT).contains(query))
                .filter(n -> worker.isEmpty() || (worker.get().id().equals(n.workId()) && grant(worker.get(),n.target()).isPresent()))
                .limit(6).forEach(n -> recent.addObject().put("id",n.id().toString()).put("title",n.title())
                        .put("mode",n.mode()).put("state",n.state()).put("result",n.output()).put("serverId",n.serverId()));
        return Optional.of(result);
    }

    Outcome propose(Turn work, int step, UUID id, JsonNode args, boolean operation) {
        UUID target;
        try { target = UUID.fromString(args.path("target").asString("")); }
        catch (IllegalArgumentException invalid) { return new Outcome("SKIPPED","TOOL_ARGUMENTS",null); }
        var destination=channel.ownedThread(work.owner(),target).filter(ChannelMapper.Thread::available);
        var origin=works.origin(work.turnId(),step);
        if (origin.isEmpty() || destination.isEmpty() || !args.isObject()) return invalid();
        String mode=operation ? "EXACT" : args.path("mode").asString("");
        String material=operation ? args.path("kind").asString("") : args.path("material").asString(null);
        if (!Session.validText(material,2000) || !Set.of("SEND","EXACT","DRAFT","ASSESS").contains(mode)) return invalid();
        var h=destination.get();
        var composition=json.createObjectNode().put("kind",operation ? material : "TEXT");
        var permissions=channel.permissions(work.owner()).orElseThrow();
        String application=channel.connection(work.owner()).orElseThrow().application();
        if (!permissions.canInitiate() || !capabilities.supports(application,operation ? material : "TEXT")) return invalid();
        if (!operation) {
            if (!Set.of("target","mode","material","mentions","replyTo","review").containsAll(args.propertyNames())) return invalid();
            if (args.hasNonNull("replyTo")) {
                if (!capabilities.supports(application,"QUOTE")) return invalid();
                String message=args.path("replyTo").asString("");
                var proof=notices.evidence(work.turnId(),h.threadId(),message).map(json::readTree);
                if (proof.isEmpty() || !proof.get().hasNonNull("serverId")) return invalid();
                composition.put("replyTo",message).put("serverId",proof.get().get("serverId").asString())
                        .put("author",proof.get().path("senderId").asString(""))
                        .put("fingerprint",proof.get().path("fingerprint").asString(""))
                        .put("preview",proof.get().path("body").asString(""));
            }
            var mentions=args.path("mentions");
            if (args.has("mentions") && (!mentions.isArray() || mentions.size()>128)) return invalid();
            var seen=new LinkedHashSet<String>();
            for (var member:mentions) {
                if (!"group".equals(h.kind()) || !member.isString() || !Session.validText(member.asString(),256)
                        || !seen.add(member.asString())) return invalid();
            }
            if (!seen.isEmpty() && !capabilities.supports(application,"MENTION")) return invalid();
            if (seen.contains("*") && (seen.size()!=1 || !capabilities.supports(application,"MENTION_ALL"))) return invalid();
            if (!seen.isEmpty()) composition.set("mentions",json.valueToTree(seen));
            boolean automatic=permissions.directSend() && !channel.privateContinuation(work.turnId()) && works.entry(work.conversationId()).equals("MAIN")
                    && args.path("review").isBoolean() && !args.get("review").asBoolean()
                    && !seen.contains("*") && Set.of("EXACT","SEND").contains(mode);
            composition.put("auto",automatic);
        } else {
            if (!"MAIN".equals(works.entry(work.conversationId()))) return invalid();
            var ids=args.path("messageIds");
            if (!ids.isArray() || ids.size()>100) return invalid();
            String value=args.path("value").asString("");
            if (Set.of("FORWARD","COMBINE","RECALL").contains(material)) {
                String source=args.path("sourceThread").asString("");
                if (ids.isEmpty() || ("RECALL".equals(material) && (ids.size()!=1 || !source.equals(h.threadId())))) return invalid();
                var evidence=composition.putArray("sources");
                var seen=new HashSet<String>();
                for (var item:ids) {
                    if (!item.isString() || !seen.add(item.asString())) return invalid();
                    var proof=notices.evidence(work.turnId(),source,item.asString()).map(json::readTree);
                    if (proof.isEmpty()) return invalid();
                    var row=proof.get();
                    if ("RECALL".equals(material) && (!"outgoing".equals(row.path("direction").asString(""))
                            || !row.hasNonNull("serverId"))) return invalid();
                    evidence.addObject().put("id",item.asString()).put("serverId",row.path("serverId").asString(""))
                            .put("fingerprint",row.path("fingerprint").asString(""))
                            .put("author",row.path("senderId").asString("")).put("preview",row.path("body").asString(""));
                }
                composition.put("sourceThread",source);
            } else {
                if (!Set.of("MARK_READ","SHARE","CONTACT","IMAGE","VOICE","FILE","VIDEO","STICKER").contains(material)
                        || !Session.validText(value,2048) || !ids.isEmpty()) return invalid();
                if ("SHARE".equals(material)) {
                    String title=args.path("title").asString("");
                    if (!Session.validText(title,200) || !(value.startsWith("https://") || value.startsWith("http://"))) return invalid();
                    composition.put("title",title);
                }
                if (Set.of("IMAGE","VOICE","FILE","VIDEO").contains(material)) {
                    UUID upload;
                    try { upload=UUID.fromString(value); } catch (IllegalArgumentException malformed) { return invalid(); }
                    var file=channel.attachment(work.owner(),upload);
                    if (file.isEmpty()) return invalid();
                    var a=file.get();
                    composition.put("sourceId",a.source()).put("fileName",a.filename())
                            .put("byteLength",a.bytes()).put("sha256",a.sha256());
                }
                composition.put("value",value);
            }
        }
        var worker = works.worker(work.conversationId());
        var watch = worker.flatMap(w -> grant(w,target));
        if (worker.isPresent() && watch.isEmpty()) return new Outcome("SKIPPED","WORK_ACCESS_CHANGED",null);
        int created = notices.propose(id,work.owner(),worker.map(WorkAccess.Item::mainId).orElse(work.conversationId()),
                work.turnId(),origin.get(),worker.map(WorkAccess.Item::id).orElse(null),
                watch.map(ChannelMapper.Watch::id).orElse(null),target,mode,material,json.writeValueAsString(composition));
        return created == 0 ? new Outcome("SKIPPED","TARGET_UNAVAILABLE_OR_NOTICE_PENDING",null)
                : new Outcome("SUCCEEDED",null,json.createObjectNode().put("noticeId",id.toString()).put("state",
                        composition.path("auto").asBoolean(false) ? "PENDING_DELIVERY" : "REVIEW"));
    }

    private static Outcome invalid() {
        return new Outcome("SKIPPED","CHECK_TARGET_MEMBERS_AND_MESSAGE_REFERENCES",null);
    }
}
