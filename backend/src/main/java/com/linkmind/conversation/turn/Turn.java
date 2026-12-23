package com.linkmind.conversation.turn;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.memory.MemoryActivity;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.memory.PersonalContext;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelClient.Input;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public record Turn(UUID turnId, UUID conversationId, String owner, Choice choice, Settings settings, UUID resumedFrom,
                   WebSearch webSearch) {
    public enum WebSearch { AUTO, SEARCH, OFF }

    public Turn(UUID turnId, UUID conversationId, String owner, Choice choice, Settings settings, UUID resumedFrom) {
        this(turnId, conversationId, owner, choice, settings, resumedFrom, null);
    }

    public enum StepFinish { FOLLOW_UP, STEERED, STOP }
    public enum ProposalAdmission { ADMITTED, STEERED, STOP }
    public record TurnView(Snapshot turn, List<Message> replies, List<ToolProgress> tools, List<ReasoningPart> reasoning,
                           List<ResultLink> results) {
        public TurnView(Snapshot turn, List<Message> replies, List<ToolProgress> tools, List<ReasoningPart> reasoning) {
            this(turn, replies, tools, reasoning, List.of());
        }
    }
    public record Snapshot(UUID id, UUID conversationId, String provider, String model, String state, String reason, long cursor, long eventsPrunedThrough, UUID resumedFrom, String reasoningEffort, WebSearch webSearch) {
        public boolean terminal() {
            return !state.equals("QUEUED") && !state.equals("RUNNING");
        }
    }
    public record Event(long sequence, String kind, JsonNode payload) {}
    public record Ending(UUID id, String state) {}
    public record Transition(String state, String reason) {}
    public record Progress(int step, List<UUID> messageIds) {}
    public record ReasoningPart(@com.fasterxml.jackson.annotation.JsonIgnore UUID conversationId, UUID turnId, int call, String block, String text, String outcome) {}
    public record ReasoningEnd(int call, String outcome) {}
    /** Exact inputs for one model request, retained across its tool calls. */
    public record Inputs(Set<UUID> messages, Set<UUID> sources, String versions) {
        public static final Inputs EMPTY = new Inputs(Set.of(), Set.of(), "[]");

        public Inputs {
            messages = Set.copyOf(messages);
            sources = Set.copyOf(sources);
        }
    }

    public record Step(int number, int decision, long cutoff, List<Message> context, Message assistant, Inputs inputs,
                       List<Definition> definitions, List<ToolProgress> facts,
                       Map<UUID, Input> nativeReplies, Map<UUID, Ending> interruptedTurns, List<UUID> operations,
                       ConversationContext.Snapshot audience) {
        public long accessVersion() { return audience.scope().grantVersion(); }
        public PersonalContext background() { return audience.background(); }
        public List<Input> instructions() { return audience.instructions(); }
        public ToolRegistry.Snapshot tools() { return audience.tools(); }
        public boolean hasPrivateContext() { return !background().facts().isEmpty(); }
        public Optional<AgentTool> declared(String name) { return tools().declared(name, definitions); }

        public Step forDecision(int decision, List<Definition> adjusted) {
            return request(number, decision, inputs, adjusted);
        }

        Step request(int number, int decision, Inputs inputs, List<Definition> adjusted) {
            return new Step(number,decision,cutoff,context,assistant,inputs,adjusted,facts,
                    nativeReplies,interruptedTurns,operations,audience);
        }
    }
    public record ToolProgress(UUID operationId, UUID turnId, int step, String tool, String state, String reason,
                               JsonNode receipt,
                               @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               MemoryActivity.Summary memoryActivity,
                               @com.fasterxml.jackson.annotation.JsonIgnore List<String> images) {
        public ToolProgress { images=images==null?List.of():List.copyOf(images); }

        public ToolProgress(UUID operationId, UUID turnId, int step, String tool, String state, String reason,
                            JsonNode receipt, MemoryActivity.Summary memoryActivity) {
            this(operationId, turnId, step, tool, state, reason, receipt, memoryActivity, List.of());
        }

        public ToolProgress withImages(List<String> evidence) {
            if (!"SUCCEEDED".equals(state) || receipt==null || evidence.isEmpty()) return this;
            return new ToolProgress(operationId,turnId,step,tool,state,reason,receipt,memoryActivity,List.copyOf(evidence));
        }
        public int evidenceHash() { return ReadReceiptBatch.evidenceHash(this); }
        public static void referenceDuplicates(ObjectMapper json, List<ToolProgress> tools, List<JsonNode> envelopes) {
            ReadReceiptBatch.referenceDuplicates(json, tools, envelopes);
        }

        public ToolProgress(UUID operationId, UUID turnId, int step, String tool, String state, String reason, JsonNode receipt) {
            this(operationId, turnId, step, tool, state, reason, receipt, null);
        }
    }
    public record Proposal(String id, String name, String fingerprint) {}
    public record Exchange(Input input, long accessVersion, List<UUID> operations) {}
}
