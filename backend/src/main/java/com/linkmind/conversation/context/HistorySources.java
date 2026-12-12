package com.linkmind.conversation.context;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.linkmind.conversation.turn.TurnJournal.redacted;

@Service
public class HistorySources {
    public static final String SOURCE_TOOL = "read_conversation_source";
    private final Definition source;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final TurnJournal journal;
    private final InputGuard guard;

    HistorySources(ConversationMapper mapper, ObjectMapper json, TurnJournal journal, InputGuard guard) {
        this.mapper = mapper;
        this.json = json;
        this.journal = journal;
        this.guard = guard;
        this.source = new Definition(SOURCE_TOOL,
                "Read one authorized original message referenced by the historical summary. "
                + "Use the exact short reference shown in the summary, such as S12. Use for exact wording and citations.",
                json.readTree("""
                    {"type":"object","properties":{"messageId":{"type":"string","description":"Exact message_ref from the summary, such as S12"}},
                     "required":["messageId"],"additionalProperties":false}
                    """), 1);
    }

    @org.springframework.context.annotation.Bean
    static AgentTool.Provider summaryCapabilities(HistorySources sources) {
        return scope -> List.of(AgentTool.local(sources.definition(), AgentTool.Policy.SUMMARY, sources::readSource));
    }

    Definition definition() { return source; }

    public Optional<UUID> resolveSource(Step step, String reference) {
        if (reference == null || reference.length() > 36) return Optional.empty();
        var matches = step.context().stream().filter(message -> step.inputs().sources().contains(message.id()))
                .filter(message -> message.reference().equals(reference)
                        || message.id().toString().equalsIgnoreCase(reference)
                        || (reference.length() == 8 && message.id().toString().regionMatches(true, 0, reference, 0, 8)))
                .limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst().id()) : Optional.empty();
    }

    @Transactional
    public ToolProgress readSource(Turn work, Step step, String callId, JsonNode args, java.util.function.Supplier<String> stop) {
        guard.lockToolScope(work);
        var row = mapper.findTool(work.turnId(), callId).orElseThrow();
        String reason = guard.toolDenial(work, step, row, stop.get(), false);
        if (!"PROPOSED".equals(row.state())) return reason == null ? journal.progress(row) : redacted(row, reason);
        if (reason != null) return journal.settle(row, new Outcome("SKIPPED", reason, null));
        String ref = args.isObject() && args.size() == 1 ? args.path("messageId").asString(null) : null;
        var id = resolveSource(step, ref);
        if (id.isEmpty()) return journal.settle(row, new Outcome("SKIPPED", "TOOL_ARGUMENTS", null));
        Message message = step.context().stream().filter(m -> m.id().equals(id.get())).findFirst().orElseThrow();
        var receipt = json.createObjectNode().put("messageId", message.id().toString())
                .put("role", message.role()).put("text", message.text());
        return journal.settle(row, new Outcome("SUCCEEDED", null, receipt));
    }
}
