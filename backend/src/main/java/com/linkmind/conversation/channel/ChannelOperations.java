package com.linkmind.conversation.channel;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.archive.ArchiveTools;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

/** The adapter runs between these transactions. Both sides validate the same trusted scope. */
@Service
public class ChannelOperations {
    private final TurnJournal journal;
    private final InputGuard guard;
    private final ChannelMapper channel;
    private final ConversationMapper mapper;
    private final WorkAccess works;
    private final NoticeMapper notices;
    private final ArchiveTools archives;
    private final ChannelTools channelTools;
    private final ChannelTurns turns;
    private final ObjectMapper json;

    ChannelOperations(TurnJournal journal, InputGuard guard, ChannelMapper channel, ConversationMapper mapper, WorkAccess works,
                      NoticeMapper notices, ArchiveTools archives, ChannelTools channelTools, ObjectMapper json, ChannelTurns turns) {
        this.turns = turns;
        this.journal = journal;
        this.guard = guard;
        this.channel=channel;
        this.mapper=mapper;
        this.works=works;
        this.notices=notices;
        this.archives=archives;
        this.channelTools=channelTools;
        this.json=json;
    }

    public record ArchiveRequest(ArchiveTools.Grant grant,ToolProgress status) {}

    @Transactional
    public ArchiveRequest beginArchive(Turn work,Step step,String callId,JsonNode args,String stop) {
        channel.lockConnections(work.owner());
        guard.lockToolScope(work);
        var row=mapper.findTool(work.turnId(),callId).orElseThrow();
        if (!row.state().equals("PROPOSED")) return new ArchiveRequest(null,journal.progress(row));
        String denied=guard.toolDenial(work,step,row,stop,false);
        if (!ArchiveTools.NAME.equals(row.tool())) denied="TOOL_CALL_CONFLICT";
        if (denied==null) {
            try {
                var grant=archives.resolve(work.owner(),work.conversationId(),works.entry(work.conversationId()),args,work.turnId());
                if (!archives.eligible(work.turnId(),grant)) throw new IllegalArgumentException();
                mapper.dispatchTool(row.operationId()).orElseThrow();
                return new ArchiveRequest(grant,null);
            } catch (ArchiveTools.AccessDenied deniedRead) {
                denied="CHANNEL_ACCESS_DENIED";
            } catch (IllegalArgumentException | java.util.NoSuchElementException unavailable) {
                denied="CHECK_HISTORY_SCOPE_AND_ARGUMENTS";
            }
        }
        return new ArchiveRequest(null,journal.settle(row,new Outcome("SKIPPED",denied,null)));
    }

    @Transactional
    public ToolProgress finishArchive(Turn work,Step step,String callId,JsonNode args,ArchiveTools.Grant grant,
                                      JsonNode response,String stop) {
        channel.lockConnections(work.owner());
        guard.lockToolScope(work);
        var row=mapper.findTool(work.turnId(),callId).orElseThrow();
        if (!row.state().equals("DISPATCHED")) return journal.progress(row);
        String denial=guard.toolDenial(work,step,row,stop,false);
        if (denial==null) {
            try {
                var fresh=archives.resolve(work.owner(),work.conversationId(),works.entry(work.conversationId()),args,work.turnId());
                if (!archives.eligible(work.turnId(),fresh) || !fresh.binding().equals(grant.binding()) || !java.util.Objects.equals(fresh.resource(),grant.resource()) || fresh.connection().version()!=grant.connection().version()
                        || !java.util.Objects.equals(fresh.watch(),grant.watch()) || !java.util.Objects.equals(fresh.progress(),grant.progress()) || !fresh.query().equals(grant.query()))
                    denial="TOOL_ACCESS_CHANGED";
            } catch (IllegalArgumentException | java.util.NoSuchElementException revoked) {
                denial="TOOL_ACCESS_CHANGED";
            }
        }
        if (denial!=null) return journal.settle(row,new Outcome("SKIPPED",denial,null));
        if (response==null) return journal.settle(row,new Outcome("FAILED","CHANNEL_DATA_UNAVAILABLE",null));
        response=archives.forAudience(work.turnId(),grant,response);
        if (!archives.record(grant,row.operationId(),work.turnId(),response))
            return journal.settle(row,new Outcome("SKIPPED","CHANNEL_SOURCE_CHANGED",null));
        return journal.settle(row,new Outcome("SUCCEEDED",null,response));
    }

    @Transactional
    public ToolProgress decideChannel(Turn work, Step step, String callId, JsonNode args, java.util.function.Supplier<String> stop) {
        // Account lock serializes decisions with switch changes and the dispatch claim.
        var connection = channel.lockTurn(work.owner(),work.turnId());
        guard.lockToolScope(work);
        var row = mapper.findTool(work.turnId(), callId).orElseThrow();
        if (!"PROPOSED".equals(row.state())) return journal.progress(row);
        boolean question = ChannelTools.ASK_OWNER.equals(row.tool());
        boolean delegate = ChannelTools.DELEGATE.name().equals(row.tool());
        String decision = delegate ? "OWNER" : question ? "ASK" : args.path("decision").asString("");
        String reason = guard.toolDenial(work, step, row, stop.get(), false, () -> true);
        boolean internal = notices.internal(work.turnId());
        if (reason == null && (connection.isEmpty() || !guard.externalInputCurrent(work) || !guard.callInputsCurrent(work,step)))
            reason = "EXTERNAL_ACCESS_CHANGED";
        if (reason != null) return journal.settle(row, new Outcome("SKIPPED", reason, null));

        var body=args.path(question ? "question" : "text");
        String text = body.isString() ? body.asString().strip() : null;
        var inbound=internal ? null : channel.turn(work.turnId()).orElseThrow();
        boolean valid = args.isObject() && (delegate
                ? args.isEmpty() && !internal && channel.ownerFollowUp(inbound) && turns.channelReplyAllowed(work.owner(),inbound)
                : question
                ? args.size() == 1 && Session.validText(text,2000)
                : args.size() == 2 && switch (decision) {
            case "QUOTE","MENTION","QUOTE_AND_MENTION" -> !internal && Session.validText(text,2000)
                    && channelTools.nativeReply(connection.orElseThrow().application(),decision)
                    && ("QUOTE".equals(decision) || channel.ownedThread(work.owner(),work.conversationId())
                        .filter(t -> "group".equals(t.kind())).isPresent());
            case "IGNORE" -> args.path("text").isNull();
            case "ACK" -> !internal && args.path("text").isNull();
            default -> false;
        });
        if (!valid) return journal.settle(row, new Outcome("SKIPPED","TOOL_ARGUMENTS",null));
        boolean nativeReply=Set.of("QUOTE","MENTION","QUOTE_AND_MENTION").contains(decision);
        int changed;
        if (delegate) {
            // Only the original message can enter MAIN. The tool has no target or replacement text.
            turns.startOwnerRequest(work.owner(),inbound.connectionId(),work.turnId(),inbound.id(),inbound.text());
            changed = 1;
        } else if (internal) {
            changed = notices.finish(work.turnId(),"ASK".equals(decision) ? "QUESTION" : "SKIPPED",text,null);
        } else {
            if (question && channel.pendingQuestion(inbound,text)) decision="ACK";
            if (nativeReply)
                text = channelTools.format(connection.orElseThrow().application()).render(text,2000);
            changed = channel.decide(inbound.id(),nativeReply ? "REPLY" : decision,"ACK".equals(decision) ? null : text);
        }
        if (nativeReply && changed==1) channel.setStyle(inbound.id(),decision);
        if (changed == 0) {
            return journal.settle(row, new Outcome("SKIPPED", "EXTERNAL_ALREADY_DECIDED", null));
        }
        var receipt = journal.settle(row, new Outcome("SUCCEEDED", null, json.createObjectNode().put("decision", decision)));
        journal.skipUnstarted(work.turnId(), "EXTERNAL_DECIDED");
        journal.endTurn(work.turnId(), "COMPLETED", "EXTERNAL_DECIDED");
        return receipt;
    }
}
