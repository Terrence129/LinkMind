package com.linkmind.conversation.notice;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.conversation.tool.LocalTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.*;

@Component
public final class NoticeTools implements LocalReadTool {
    public static final String PROPOSE = "propose_message";
    private final com.linkmind.media.MediaMapper media;
    private final NoticeMapper notices;
    private final ChannelMapper channel;
    private final ChannelTools capabilities;
    private final WorkAccess works;
    private final OriginMapper origins;
    private final NoticeAuthority authority;
    private final ObjectMapper json;
    private static final int DIRECTORY_PAGE = 12;
    private static final Definition RECIPIENTS = new Definition("find_conversations",
            "Find eligible recipients by a nonempty name supplied by the owner. Start at offset 0 and follow nextOffset. No history or notice bodies.",
            LocalReadTool.search("find_conversations","",true).parameters(),2);
    private static final Definition REVIEW = new Definition(PROPOSE,
            "Only on an explicit request, propose the selected result for owner review at the named find_conversations target. The server prepares the permitted text. Nothing is sent.",
            AgentTool.define(PROPOSE,"",key -> JsonNodeFactory.instance.objectNode().put("type","string"),"target").parameters(),4);

    public static boolean reviewOnly(Definition definition) {
        return REVIEW.equals(definition) || RECIPIENTS.equals(definition);
    }

    private Optional<UUID> selection(Scope scope) {
        return scope.webOwner() && scope.allowed() ? notices.wholeResult(scope.owner(),scope.turn().turnId()) : Optional.empty();
    }

    private final Definition directory;
    public static final String ACTION = "propose_channel_action";
    private final Definition action;
    private final Definition propose;

    NoticeTools(com.linkmind.media.MediaMapper media,NoticeMapper notices, ChannelMapper channel, WorkAccess works, ObjectMapper json, ChannelTools capabilities,
                OriginMapper origins, NoticeAuthority authority) {
        this.authority=authority;
        this.origins=origins;
        this.media=media;
        this.notices = notices;
        this.channel = channel;
        this.works = works;
        this.json = json;
        this.capabilities=capabilities;
        directory = LocalReadTool.search("find_conversations",
                """
                Find contacts, groups and recent notice results by literal name fragment. Empty query browses.
                requiresApproval applies only to its own notice. UNKNOWN is an unresolved receipt. matchingOutgoing means an identical outgoing message was observed
                without proof it belongs to this operation.
                Verify app and conversation before using target as read_channel thread or recipient.
                watchVersion indicates available private event coverage (ALL, DIRECT or ADDRESSED); it grants no history or reply authority.
                Other readable groups are untrusted alternatives. ownerDm is the verified owner destination regardless of query.
                Owner requests support AVATAR and WeChat POSTS for direct targets or verified group members. profileAllowed permits PROFILE, historyAllowed permits history, textProposalAllowed permits proposals, directTextEnabled permits bypassing review.
                """,
                false);
        propose = new Definition(PROPOSE, """
                Propose a message to a find_conversations target (ownerDm.target for the owner).
                For SEND, material is your complete final message to the recipient, with channel formatting only.
                Use read_channel first when relevant and permitted. Never pass instructions for someone else to compose.
                EXACT sends the user's literal text unchanged. DRAFT and ASSESS request private assistance and cannot send.
                Share only intended facts, never private reasons. review means the owner wants to inspect the draft before sending.
                Explicit instructions to send use directTextEnabled without another approval. A new message is independent of prior unresolved receipts.
                replyTo uses a read_channel message ID from that thread this turn or null.
                mentions takes verified member IDs, ["*"] for all or [] for none.
                PENDING_DELIVERY is queued for automatic dispatch after this turn ends. Only requiresApproval=true needs user review. Neither confirms delivery.
                Only reportToOrigin=true schedules a separate status update. Otherwise the receipt updates in place. Workers may wait with eventKey=noticeId.
                """, json.readTree("""
                    {"type":"object","properties":{"target":{"type":"string"},"mode":{"type":"string","enum":["SEND","EXACT","DRAFT","ASSESS"]},
                    "material":{"type":"string","maxLength":2000},"replyTo":{"type":["string","null"]},
                    "mentions":{"type":"array","items":{"type":"string"}},"review":{"type":"boolean"}},
                    "required":["target","mode","material","replyTo","mentions","review"],"additionalProperties":false}
                    """), 3);
        action = new Definition(ACTION, """
                Propose for a find_conversations target. Only private owner requests to FORWARD, COMBINE or FAVORITE can use standing grants.
                Use ordered messageIds from read_channel this turn. FORWARD/COMBINE need sourceThread.
                FAVORITE targets one message in its own thread. RECALL targets one own outgoing message.
                Use value for MARK_READ readStateVersion, SHARE public URL (with title), CONTACT or STICKER ID,
                or an owner-uploaded attachment ID. WeChat FILE/IMAGE also accept generated artifact IDs from this chat for review.
                Use null or [] for unused fields. Never invent IDs, pass paths or claim delivery from a proposal.
                """,json.readTree("""
                    {"type":"object","additionalProperties":false,"properties":{"target":{"type":"string"},
                    "kind":{"type":"string","enum":["FORWARD","COMBINE","FAVORITE","RECALL","MARK_READ","SHARE","CONTACT","IMAGE","VOICE","FILE","VIDEO","STICKER"]},
                    "sourceThread":{"type":["string","null"]},"messageIds":{"type":"array","items":{"type":"string"}},
                    "value":{"type":["string","null"]},"title":{"type":["string","null"]}},
                    "required":["target","kind","sourceThread","messageIds","value","title"]}
                    """), 1);
    }

    public Definition definition() { return directory; }
    public Definition definition(Scope scope) { return selection(scope).isPresent() ? RECIPIENTS : directory; }

    @org.springframework.context.annotation.Bean
    LocalTool noticeProposal() { return proposal(false); }

    @org.springframework.context.annotation.Bean
    LocalTool channelAction() { return proposal(true); }

    private boolean authorized(Scope scope, boolean write, boolean action) {
        if (!scope.allowed() || !scope.personal() && (action || !"WORKER".equals(scope.entry()))) return false;
        boolean enabled=channel.connections(scope.owner()).stream().anyMatch(c -> {
            if (!c.enabled()) return false;
            boolean text=capabilities.supports(c.application(),"TEXT");
            boolean actions=capabilities.hasActions(c.application());
            if (write) return (action ? actions : text)
                    && channel.permissions(scope.owner(),c.id()).filter(ChannelMapper.Permissions::canInitiate).isPresent();
            return text || actions || channel.permissions(scope.owner(),c.id())
                    .filter(p -> p.archiveRead() || scope.webOwner() && p.receiveReplies()).isPresent()
                    || channel.overrides(scope.owner(),c.id()).stream().anyMatch(a -> a.history() || scope.webOwner() && a.observeAll());
        });
        if (!enabled) return false;
        var turn=scope.turn().turnId();
        if (notices.sharingDenied(turn) && (write || selection(scope).isPresent())) return false;
        if (scope.personal() && write) return notices.directTextInput(turn,null);
        if (!origins.current(scope.owner(),turn)) return false;
        if (scope.personal()) return scope.webOwner() || "MAIN".equals(scope.entry()) && channel.ownerTurnAllowed(turn);
        return notices.watched(scope.owner(),scope.conversationId(),write);
    }

    private LocalTool proposal(boolean operation) {
        return new LocalTool() {
            public Definition definition() { return operation ? action : propose; }
            public Definition definition(Scope scope) { return !operation && selection(scope).isPresent() ? REVIEW : definition(); }
            public boolean available(Scope scope) {
                return authorized(scope,true,operation);
            }
            public void lockResource(String owner) {
                channel.lockConnections(owner);
                origins.lock(owner);
            }
            public Outcome execute(Scope scope, Turn work, int step, UUID id, JsonNode args) {
                return propose(scope, work, step, id, args, operation);
            }
        };
    }

    public boolean available(Scope scope) {
        return authorized(scope,false,false);
    }

    private Optional<WorkAccess.Item> worker(Scope scope) {
        return "WORKER".equals(scope.entry()) ? works.worker(scope.conversationId()) : Optional.empty();
    }

    private Optional<ChannelMapper.Watch> grant(WorkAccess.Item item, UUID target) {
        return channel.watch(target,item.id()).filter(s -> item.id().equals(s.workId()) && s.replyScope() != null);
    }

    // A selected result has a separate directory. No contact history, standing grants or
    // previous notices enter this exchange. Bound provider checks even for a large roster.
    private JsonNode recipients(Scope scope, UUID message, String query, int offset) {
        var result=json.createObjectNode().put("requiresApproval",true);
        var targets=result.putArray("conversations");
        int skipped=0, checked=0;
        for (var c:channel.connections(scope.owner())) {
            if (!c.enabled() || !capabilities.supports(c.application(),"TEXT")
                    || capabilities.sendBlock(c.application())!=null) continue;
            for (var h:channel.threads(scope.owner(),c.id())) {
                if (!h.available() || !h.title().toLowerCase(Locale.ROOT).contains(query)) continue;
                if (skipped++<offset) continue;
                if (checked++==DIRECTORY_PAGE) return result.put("nextOffset",(long)offset+DIRECTORY_PAGE);
                if (authority.sharing().filter(s -> s.recipient(scope.owner(),scope.conversationId(),
                        message,h.conversationId())).isEmpty()) continue;
                targets.addObject().put("target",h.conversationId().toString()).put("title",h.title())
                        .put("kind",h.kind()).put("application",c.label());
            }
        }
        return result;
    }

    @Override public Outcome execute(Scope scope, Turn work, int step, UUID id, JsonNode args) {
        var outcome=LocalReadTool.super.execute(scope,work,step,id,args);
        var page=outcome.receipt();
        if (page!=null && page.path("requiresApproval").asBoolean(false)
                && page.path("conversations").isEmpty() && !page.has("nextOffset")) return denied();
        return outcome;
    }

    public Optional<JsonNode> read(Scope scope, JsonNode args) {
        var offset = args.path("offset");
        if (!LocalReadTool.validSearch(args)) return Optional.empty();
        var worker = worker(scope);
        if (!scope.personal() && worker.isEmpty()) return Optional.empty();
        var query = args.path("query").asString().toLowerCase(Locale.ROOT);
        var selected=selection(scope);
        if (selected.isPresent()) return query.isBlank() ? Optional.empty()
                : Optional.of(recipients(scope,selected.get(),query,offset.asInt()));
        var result = json.createObjectNode();
        var targets = result.putArray("conversations");
        var routes=channel.connections(scope.owner()).stream().filter(ChannelMapper.Connection::enabled).toList();
        boolean direct=scope.personal() && notices.directTextInput(scope.turn().turnId(),null);
        boolean privateInput=direct && !channel.privateContinuation(scope.turn().turnId());
        var alternatives=json.createArrayNode();
        boolean personal=scope.personal();
        boolean suggest=scope.ownerIngress() && "MAIN".equals(scope.entry()) && !query.isBlank() && offset.asInt()==0;
        if (scope.ownerIngress() && worker.isEmpty()) notices.ownerDm(scope.turn().turnId()).ifPresent(dm -> {
            String block=capabilities.sendBlock(dm.application());
            boolean allowed=block==null && dm.canInitiate() && capabilities.supports(dm.application(),"TEXT");
            var ownerDm=result.putObject("ownerDm").put("target",dm.target().toString()).put("application",dm.label())
                    .put("textProposalAllowed",allowed).put("directTextEnabled",direct && allowed && dm.directSend());
            if (dm.canInitiate() && block!=null) ownerDm.put("sendUnavailable",block);
        });
        int skip=offset.asInt();
        // Reserve space for each application even when the first one has a large roster.
        outer: for (var c:routes) {
            int remaining=suggest ? Math.ceilDiv(DIRECTORY_PAGE,routes.size()) : 0;
            var grants=channel.permissions(scope.owner(),c.id()).orElseThrow();
            var paired=channel.ownerLink(scope.owner(),c.id()).map(ChannelMapper.OwnerLink::threadId);
            var overrides=channel.overrides(scope.owner(),c.id());
            var profiles=overrides.stream().filter(a->worker.isEmpty() && Boolean.TRUE.equals(a.explore()))
                    .map(ChannelMapper.Access::id).collect(java.util.stream.Collectors.toSet());
            var scoped=overrides.stream().filter(ChannelMapper.Access::history)
                    .map(ChannelMapper.Access::id).collect(java.util.stream.Collectors.toSet());
            var observed=overrides.stream().filter(ChannelMapper.Access::observeAll)
                    .map(ChannelMapper.Access::id).collect(java.util.stream.Collectors.toSet());
            boolean canPropose=grants.canInitiate() && capabilities.supports(c.application(),"TEXT");
            String block=capabilities.sendBlock(c.application());
            var flags=json.createObjectNode().put("application",c.label())
                    .put("directTextEnabled",direct && canPropose && grants.directSend() && block==null)
                    .put("directForwardAndFavoriteEnabled",privateInput && grants.directSend() && capabilities.supports(c.application(),"FORWARD"))
                    .put("accountHistory",worker.isEmpty() && grants.archiveRead());
            if (canPropose && block!=null) flags.put("sendUnavailable",block);
            if (routes.size()==1) result.setAll(flags);
            for (var h:channel.threads(scope.owner(),c.id())) {
                if (!(personal && h.available()) && !profiles.contains(h.conversationId()) && !grants.canInitiate() && !grants.archiveRead() && !scoped.contains(h.conversationId())
                        && !(privateInput && grants.receiveReplies())) continue;
                if (paired.filter(h.threadId()::equals).isPresent()) continue;
                var watch=worker.flatMap(w->channel.watch(h.conversationId(),w.id()));
                if ("WORKER".equals(scope.entry()) && watch.isEmpty()) continue;
                boolean readable=(grants.archiveRead() || scoped.contains(h.conversationId()))
                        && watch.filter(w -> channel.eventOnly(w.id())).isEmpty();
                if (!h.title().toLowerCase(Locale.ROOT).contains(query)) {
                    if (remaining>0 && readable && "group".equals(h.kind()) && alternatives.size()<DIRECTORY_PAGE) {
                        alternatives.addObject().put("application",c.label()).put("title",h.title())
                                .put("target",h.conversationId().toString());
                        remaining--;
                    }
                    continue;
                }
                if (skip>0) { skip--; continue; }
                if (targets.size()==DIRECTORY_PAGE) { result.put("nextOffset",offset.asLong()+DIRECTORY_PAGE); break outer; }
                var target=targets.addObject().put("target",h.conversationId().toString()).put("title",h.title())
                        .put("kind",h.kind()).put("threadId",h.threadId())
                        .put("historyAllowed",readable).setAll(flags)
                        .put("textProposalAllowed",canPropose && block==null && (worker.isEmpty() || watch.map(ChannelMapper.Watch::replyScope).isPresent()));
                if (scope.webOwner() && h.available() && (observed.contains(h.conversationId()) || grants.receiveReplies()))
                    target.put("watchVersion",c.version()).put("watchCoverage",observed.contains(h.conversationId())
                            ? "ALL" : "direct".equals(h.kind()) ? "DIRECT" : "ADDRESSED");
                if (profiles.contains(h.conversationId())) target.put("profileAllowed",true);
                if (privateInput && grants.receiveReplies()) target.put("receptionRevision",h.guidanceRevision());
            }
        }
        if (targets.isEmpty() && !alternatives.isEmpty()) result.set("otherReadableGroups",alternatives);
        var recent = result.putArray("notices");
        notices.recent(scope.owner(),worker.map(WorkAccess.Item::originConversationId).orElse(scope.conversationId()),
                scope.turn().turnId(),worker.map(WorkAccess.Item::id).orElse(null)).stream()
                .filter(n -> n.title().toLowerCase(Locale.ROOT).contains(query))
                .filter(n -> worker.isEmpty() || (worker.get().id().equals(n.workId()) && grant(worker.get(),n.target()).isPresent()))
                .limit(6).map(n -> authority.forReader(scope.owner(),n,false)).forEach(n -> {
                    var details=json.readTree(n.composition());
                    String state=NoticeMapper.deliveryState(n.state(),details.path("auto").asBoolean(false));
                    String reason=n.failureReason();
                    if (reason==null && "FAILED".equals(state)) reason=details.path("evidence").path("detail").asString(null);
                    var item=recent.addObject().put("id",n.id().toString()).put("title",n.title())
                            .put("application",n.label()).put("mode",n.mode()).put("state",state).put("requiresApproval","REVIEW".equals(state))
                            .put("failureReason",reason).put("result",n.output()).put("serverId",n.serverId());
                    if (details.path("evidence").path("matchingOutgoing").asBoolean(false)) item.put("matchingOutgoing",true);
                });
        return Optional.of(result);
    }

    private Outcome propose(Scope scope, Turn work, int step, UUID id, JsonNode args, boolean operation) {
        UUID target;
        try { target = UUID.fromString(args.path("target").asString("")); }
        catch (IllegalArgumentException invalid) { return new Outcome("SKIPPED","TOOL_ARGUMENTS",null); }
        var destination=channel.ownedThread(work.owner(),target).filter(ChannelMapper.Thread::available);
        var origin=scope.webOwner()
                ? origins.web(work.owner(),work.conversationId(),work.turnId(),id).map(Origin::messageId)
                : works.origin(work.turnId(),step);
        var selected=operation ? Optional.<UUID>empty() : selection(scope);
        boolean review=selected.isPresent();
        if (review && (!selected.equals(origin) || destination.isEmpty())) return denied();
        if (origin.isEmpty() || destination.isEmpty() || !args.isObject()) return invalid();
        if (scope.personal() && !notices.directTextInput(work.turnId(),origin.get())) return invalid();
        if (review && (!args.propertyNames().equals(Set.of("target"))
                || !target.toString().equals(args.path("target").asString(null)))) return invalid();
        String mode=operation || review ? "EXACT" : args.path("mode").asString("");
        String material=operation ? args.path("kind").asString("") : args.path("material").asString(null);
        if (!review && (!Session.validText(material,2000) || !Set.of("SEND","EXACT","DRAFT","ASSESS").contains(mode))) return invalid();
        var h=destination.get();
        var composition=json.createObjectNode().put("kind",operation ? material : "TEXT");
        var route=channel.connection(work.owner(),h.connectionId()).filter(ChannelMapper.Connection::enabled);
        if (route.isEmpty()) return review ? denied() : invalid();
        var permissions=channel.permissions(work.owner(),h.connectionId()).orElseThrow();
        String application=route.get().application();
        if (!permissions.canInitiate() || !capabilities.supports(application,operation ? material : "TEXT"))
            return review ? denied() : invalid();
        if (channel.ownerLink(work.owner(),h.connectionId()).filter(l -> h.threadId().equals(l.threadId())).isPresent()) {
            if (review) return denied();
            if (operation || notices.ownerDm(work.turnId()).map(NoticeMapper.OwnerDm::target).filter(target::equals).isEmpty()) return invalid();
            composition.put("ownerDm",true);
        }
        boolean direct=!review && permissions.directSend() && scope.personal()
                && (!operation || !channel.privateContinuation(work.turnId()));
        if (review) {
            composition.put("auto",false);
        } else if (!operation) {
            if (!Set.of("target","mode","material","mentions","replyTo","review").containsAll(args.propertyNames())) return invalid();
            if (args.hasNonNull("replyTo")) {
                if (!capabilities.supports(application,"QUOTE")) return invalid();
                String message=args.path("replyTo").asString("");
                var proof=notices.evidence(work.turnId(),target,h.threadId(),message).map(json::readTree);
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
            boolean automatic=direct
                    && args.path("review").isBoolean() && !args.get("review").asBoolean()
                    && !seen.contains("*") && Set.of("EXACT","SEND").contains(mode);
            composition.put("auto",automatic);
            if (automatic && channel.ownerIngress(work.turnId())) composition.put("reportToOrigin",true);
        } else {
            if (!scope.personal()) return invalid();
            var ids=args.path("messageIds");
            if (!ids.isArray() || ids.size()>100) return invalid();
            String value=args.path("value").asString("");
            if (Set.of("FORWARD","COMBINE","FAVORITE","RECALL").contains(material)) {
                String source=args.path("sourceThread").asString("");
                if (ids.isEmpty() || (Set.of("FAVORITE","RECALL").contains(material)
                        && (ids.size()!=1 || !source.equals(h.threadId())))) return invalid();
                var evidence=composition.putArray("sources");
                var seen=new HashSet<String>();
                for (var item:ids) {
                    if (!item.isString() || !seen.add(item.asString())) return invalid();
                    var proof=notices.evidence(work.turnId(),target,source,item.asString()).map(json::readTree);
                    if (proof.isEmpty()) return invalid();
                    var row=proof.get();
                    if ("RECALL".equals(material) && (!"outgoing".equals(row.path("direction").asString(""))
                            || !row.hasNonNull("serverId"))) return invalid();
                    evidence.addObject().put("id",item.asString()).put("serverId",row.path("serverId").asString(""))
                            .put("fingerprint",row.path("fingerprint").asString(""))
                            .put("author",row.path("senderId").asString("")).put("preview",row.path("body").asString(""));
                }
                composition.put("sourceThread",source);
                composition.put("auto",direct && Set.of("FAVORITE","FORWARD","COMBINE").contains(material));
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
                    var file=channel.attachment(work.owner(),target,upload);
                    if (file.isPresent()) {
                        var a=file.get();
                        composition.put("sourceId",a.source()).put("fileName",a.filename())
                                .put("byteLength",a.bytes()).put("sha256",a.sha256());
                    } else {
                        if (!"wechat".equals(application)) return invalid();
                        var info=media.list(work.conversationId()).stream().filter(i->i.generated() && i.id().equals(upload))
                                .findFirst().orElse(null);
                        if (info==null || !material.equals("png".equals(info.kind())?"IMAGE":"FILE")) return invalid();
                        var data=media.file(work.conversationId(),upload).orElseThrow();
                        composition.put("generated",true).put("fileName",info.name()).put("byteLength",info.size())
                                .put("sha256",com.linkmind.Sha256.hex(data.payload()));
                    }
                }
                composition.put("value",value);
            }
        }
        var worker = worker(scope);
        var watch = worker.flatMap(w -> grant(w,target));
        if (!scope.personal() && watch.isEmpty()) return new Outcome("SKIPPED","WORK_ACCESS_CHANGED",null);
        String block=capabilities.sendBlock(application);
        if (block!=null && Set.of("SEND","EXACT").contains(mode))
            return new Outcome("SKIPPED","CHANNEL_SEND_UNAVAILABLE",json.createObjectNode()
                    .put("state","NOT_SENT").put("reason",block).put("reportToOrigin",false));
        String options=json.writeValueAsString(composition);
        if (review) {
            material=authority.sharing().flatMap(s -> s.prepare(work.owner(),work.turnId(),id,target,options)).orElse(null);
            if (!Session.validText(material,2000)) return denied();
        } else if (notices.usesResult(work.owner(),work.turnId(),id)) {
            return denied("This request depends on protected material. Sharing it requires separate authorization.");
        }
        int created = notices.propose(id,work.owner(),worker.map(WorkAccess.Item::originConversationId).orElse(work.conversationId()),
                work.turnId(),origin.get(),worker.map(WorkAccess.Item::id).orElse(null),
                watch.map(ChannelMapper.Watch::id).orElse(null),target,mode,material,options,direct && !operation);
        boolean automatic=composition.path("auto").asBoolean(false);
        return created == 0 ? new Outcome("SKIPPED","TARGET_UNAVAILABLE_OR_NOTICE_PENDING",null)
                : new Outcome("SUCCEEDED",null,json.createObjectNode().put("noticeId",id.toString()).put("state",
                        NoticeMapper.deliveryState("REVIEW",automatic)).put("requiresApproval",!automatic)
                        .put("reportToOrigin",composition.path("reportToOrigin").asBoolean(false)));
    }

    private static Outcome denied() {
        return denied("Sharing the selected result with the named recipient was not authorized.");
    }

    private static Outcome denied(String detail) {
        return new Outcome("SKIPPED","SHARE_NOT_AUTHORIZED",JsonNodeFactory.instance.objectNode()
                .put("state","NOT_SENT").put("stage","LOCAL_AUTHORIZATION").put("retryable",false)
                .put("detail",detail + " LinkMind blocked this locally before contacting the channel. "
                        + "Do not infer a channel restriction, retry, or switch recipients."));
    }

    private static Outcome invalid() {
        return new Outcome("SKIPPED","CHECK_TARGET_MEMBERS_AND_MESSAGE_REFERENCES",null);
    }
}
