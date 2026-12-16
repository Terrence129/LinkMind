package com.linkmind.conversation.context;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static com.linkmind.conversation.turn.TurnJournal.redacted;

@Service
record HistorySources(ConversationMapper mapper, ObjectMapper json, TurnJournal journal,
                      InputGuard guard, TransactionTemplate tx)
        implements AgentTool.Provider {
    static final String SOURCE_TOOL = "read_conversation_source";

    private static final Definition SOURCE = AgentTool.define(SOURCE_TOOL,
            "Read the original message behind a summary reference for exact wording or citation.",
            key -> JsonNodeFactory.instance.objectNode().put("type", "string")
                    .put("description", "Exact message_ref from the summary, such as S12"), "messageId");

    public List<AgentTool> tools(AgentTool.Scope scope) {
        return List.of(new AgentTool(SOURCE, AgentTool.Policy.SUMMARY, call -> tx.execute(status -> readSource(call))));
    }

    private Optional<Message> resolveSource(Step step, String reference) {
        if (reference == null || reference.length() > 36) return Optional.empty();
        var matches = step.context().stream().filter(message -> step.inputs().sources().contains(message.id()))
                .filter(message -> message.reference().equals(reference)
                        || message.id().toString().equalsIgnoreCase(reference)
                        || (reference.length() == 8 && message.id().toString().regionMatches(true, 0, reference, 0, 8)))
                .limit(2).toList();
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    private ToolProgress readSource(AgentTool.Call call) {
        var work = call.turn();
        var step = call.step();
        var args = call.arguments();
        guard.lockToolScope(work);
        var row = mapper.findTool(work.turnId(), call.id()).orElseThrow();
        String reason = guard.toolDenial(work, step, row, call.budget().stopped(), false);
        if (!"PROPOSED".equals(row.state())) return reason == null ? journal.progress(row) : redacted(row, reason);
        if (reason != null) return journal.settle(row, new Outcome("SKIPPED", reason, null));
        String ref = args.isObject() && args.size() == 1 ? args.path("messageId").asString(null) : null;
        var resolved = resolveSource(step, ref);
        if (resolved.isEmpty()) return journal.settle(row, new Outcome("SKIPPED", "TOOL_ARGUMENTS", null));
        var message = resolved.get();
        var receipt = json.createObjectNode().put("messageId", message.id().toString())
                .put("role", message.role()).put("text", message.text());
        return journal.settle(row, new Outcome("SUCCEEDED", null, receipt));
    }
}
