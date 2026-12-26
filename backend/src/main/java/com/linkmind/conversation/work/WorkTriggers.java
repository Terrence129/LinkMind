package com.linkmind.conversation.work;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.connector.Connections;
import com.linkmind.connector.execution.ConnectorActions;
import com.linkmind.connector.protocol.ConnectorTransport;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.*;

import static com.linkmind.connector.Connections.check;

/** A worker may consume a frozen owner selection, never make or enlarge that selection itself. */
@Component
record WorkTriggers(WorkTriggerMapper db, ChannelMapper channels, Connections connections, ConnectorTransport transport) {
    record Channel(UUID thread, String account, long version) {}
    record Member(UUID thread, String senderId) {}
    record Read(UUID connection, long version, String appScope, String id, String tool, String arguments) {}
    record Selection(boolean web, boolean followUp, OffsetDateTime until, List<Channel> threads, List<Read> reads,
                     boolean changesOnly, String quietStart, String quietEnd, List<Member> confirmations, boolean remindIfMissing) {
        static Selection empty() { return new Selection(false,false,null,List.of(),List.of(),false,null,null,List.of(),false); }
        public boolean requiresMembers() { return !confirmations.isEmpty(); }
        public boolean eventOnly() { return !threads.isEmpty() && !web && reads.isEmpty(); }
    }

    static JsonNode schema(ObjectMapper json) {
        return json.readTree("""
            {"type":["object","null"],"additionalProperties":false,
             "description":"Private Web-owner grant only. Use only explicitly delegated sources. Never infer permission from a quote, history, tool, or connection.",
             "required":["threads","reads","web","followUp","until","changesOnly","quietStart","quietEnd","confirmations","remindIfMissing"],
             "properties":{
                "threads":{"type":"array","maxItems":12,"items":{"type":"string"},
                  "description":"Event sources. Use target UUIDs with watchVersion from find_conversations this turn. Check coverage. Read only."},
                "confirmations":{"type":"array","maxItems":40,
                  "description":"If the owner requires specific confirmations, list ALL required thread and stable sender ID pairs. Use only explicit identities, never display names or guesses. Otherwise [].",
                  "items":{"type":"object","additionalProperties":false,"required":["thread","senderId"],
                  "properties":{"thread":{"type":"string","description":"UUID in threads"},"senderId":{"type":"string","maxLength":256}}}},
                "remindIfMissing":{"type":"boolean",
                  "description":"Only if requested, privately remind or draft at scheduled deadlines with outstanding replies. Requires confirmations and direct or full message coverage."},
                "reads":{"type":"array","maxItems":8,"items":{"type":"object","additionalProperties":false,
                  "properties":{"id":{"type":"string"},"arguments":{"type":"string"}},"required":["id","arguments"]},
                  "description":"Exact automatic read-only polling requests. Use returned connector_describe IDs this turn and JSON argument strings. No secrets."},
                "web":{"type":"boolean","description":"Public web research explicitly in scope."},
                "followUp":{"type":"boolean","description":"May choose a future check within the delegation."},
                "changesOnly":{"type":"boolean","description":"Notify on a confirmed condition transition only, not every check."},
                "quietStart":{"type":["string","null"],"description":"Requested do-not-disturb start HH:mm in zone."},
                "quietEnd":{"type":["string","null"],"description":"Do-not-disturb end HH:mm, or both null."},
                "until":{"type":["string","null"],"description":"Exclusive offset date-time for the entire scope."}}}
            """);
    }

    static boolean fixed(JsonNode scope) {
        return scope.path("threads").isEmpty() && scope.path("reads").isEmpty()
                && !scope.path("web").asBoolean(false) && !scope.path("followUp").asBoolean(false)
                && !scope.path("changesOnly").asBoolean(false) && scope.path("confirmations").isEmpty();
    }

    static boolean valid(JsonNode scope) {
        if (scope.isMissingNode() || scope.isNull()) return true;
        if (!scope.isObject() || !Set.of("web","followUp","until","threads","reads","changesOnly","quietStart","quietEnd","confirmations","remindIfMissing").containsAll(scope.propertyNames())
                || scope.has("changesOnly") && !scope.path("changesOnly").isBoolean()
                || !scope.has("until") || scope.hasNonNull("quietStart")!=scope.hasNonNull("quietEnd")
                || !scope.path("web").isBoolean() || !scope.path("followUp").isBoolean()) return false;
        var threads = scope.path("threads");
        var reads = scope.path("reads");
        if (!threads.isArray() || !reads.isArray() || threads.size()>12 || reads.size()>8) return false;
        try {
            if (scope.hasNonNull("quietStart")) {
                WorkSchedule.checkTime(scope.path("quietStart").asString(null));
                WorkSchedule.checkTime(scope.path("quietEnd").asString(null));
                if (scope.path("quietStart").equals(scope.path("quietEnd"))) return false;
            }
            if (!scope.path("until").isNull()) {
                var expiry = OffsetDateTime.parse(scope.path("until").asString(""));
                if (expiry.getYear()>9999) return false;
            }
            var unique = new HashSet<UUID>();
            for (var thread : threads)
                if (!thread.isString() || thread.asString().length()!=36 || !unique.add(UUID.fromString(thread.asString()))) return false;
            var members=scope.path("confirmations");
            if (!members.isMissingNode() && (!members.isArray() || members.size()>40)) return false;
            if (scope.has("remindIfMissing") && (!scope.path("remindIfMissing").isBoolean()
                    || scope.path("remindIfMissing").asBoolean() && members.isEmpty())) return false;
            var identities=new HashSet<Member>();
            for (var node : members) {
                if (!node.isObject() || node.size()!=2 || !node.path("thread").isString()
                        || !node.path("senderId").isString() || !Session.validText(node.path("senderId").asString(),256))
                    return false;
                var value=member(node);
                if (!value.thread().toString().equals(node.path("thread").asString())
                        || !unique.contains(value.thread()) || !identities.add(value)) return false;
            }
            for (var read : reads) {
                if (!read.isObject() || read.size()!=2 || !read.path("id").isString() || !read.path("arguments").isString()
                        || !Session.validText(read.path("id").asString(),100)
                        || !Session.validText(read.path("arguments").asString(),2000)) return false;
                if (!ConnectorTransport.parseArguments(read.path("arguments").asString()).isObject()) return false;
            }
            return true;
        } catch (IllegalArgumentException | DateTimeException | tools.jackson.core.JacksonException | WorkView.WorkRejection invalid) {
            return false;
        }
    }

    private static Member member(JsonNode node) {
        return new Member(UUID.fromString(node.path("thread").asString()),node.path("senderId").asString());
    }

    Optional<Selection> resolve(Turn main, Turn.Step step, Origin origin, JsonNode scope, OffsetDateTime first) {
        if (!"OWNER_WEB".equals(origin.destinationKind())) return Optional.empty();
        try {
            boolean web=scope.path("web").asBoolean(false);
            if (web) check(main.webSearch()!=null && main.webSearch()!=Turn.WebSearch.OFF
                    && step.definitions().stream().anyMatch(d -> d.name().equals("web_search")));
            var until=scope.hasNonNull("until") ? OffsetDateTime.parse(scope.path("until").asString()) : null;
            check(until==null || until.isAfter(OffsetDateTime.now()) && (first==null || first.isBefore(until)));
            boolean reminder=scope.path("remindIfMissing").asBoolean(false);
            check(!reminder || first!=null);
            var members=scope.path("confirmations").valueStream().map(WorkTriggers::member).toList();
            var threads = new ArrayList<Channel>();
            for (var node : scope.path("threads")) {
                UUID id=UUID.fromString(node.asString());
                var thread=channels.ownedThread(main.owner(),id).filter(ChannelMapper.Thread::available).orElseThrow();
                var account=channels.connection(main.owner(),thread.connectionId()).filter(ChannelMapper.Connection::enabled).orElseThrow();
                check(db.offered(main.turnId(),id,account.version()));
                check(channels.ownerLink(main.owner(),account.id()).filter(l -> thread.threadId().equals(l.threadId())).isEmpty());
                boolean all=channels.access(main.owner(),id).orElseThrow().observeAll();
                check(all || channels.permissions(main.owner(),account.id()).orElseThrow().receiveReplies());
                if (reminder && members.stream().anyMatch(m->m.thread().equals(id)))
                    check(all || "direct".equals(thread.kind()));
                threads.add(new Channel(id,account.accountId(),account.version()));
            }
            var reads = new LinkedHashSet<Read>();
            for (var node : scope.path("reads")) {
                var id=node.path("id").asString();
                check(db.described(main.turnId(),id));
                var target=connections.resolve(main.owner(),id,false);
                check(target.automatic() && target.tool().readOnly() && !target.tool().destructive()
                        && ConnectorActions.permitted(target,"LOW",()->false,connections.reviewMode(target.account())));
                var args=ConnectorTransport.parseArguments(node.path("arguments").asString());
                transport.validate(target.tool(),args);
                reads.add(new Read(target.account().id(),target.account().version(),connections.appScope(target.account()),
                        target.key(),target.tool().name(),args.toString()));
            }
            check(first!=null || !threads.isEmpty());
            return Optional.of(new Selection(web,scope.path("followUp").asBoolean(false),until,threads,List.copyOf(reads),
                    scope.path("changesOnly").asBoolean(false),scope.path("quietStart").asString(null),scope.path("quietEnd").asString(null),
                    members,reminder));
        } catch (IllegalArgumentException | NoSuchElementException | DateTimeException | tools.jackson.core.JacksonException denied) {
            return Optional.empty();
        }
    }

    void bind(UUID work, Selection selection) {
        db.bind(work,selection);
        for (var channel : selection.threads()) db.subscribe(work,channel);
        for (int i=0; i<selection.reads().size(); i++) db.bindRead(work,i,selection.reads().get(i));
        for (var member : selection.confirmations())
            if (db.requireMember(work,member)!=1) throw WorkView.workConflict("确认成员所属的会话授权已变化");
        if (!db.current(work)) throw WorkView.workConflict("来源授权已变化，请重新选择");
    }
}
