package com.linkmind.conversation.context;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.memory.MemoryTools;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.SessionAccess;
import com.linkmind.conversation.turn.Turn.Exchange;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.model.ModelClient.Input;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class StepContext {
    private final ConversationMapper mapper;
    private final WorkAccess works;
    private final SessionAccess chats;
    private final ConversationContext conversationContext;
    private final MemoryTools memoryTools;
    private final AudienceDraft drafts;
    private final ChannelMapper channel;
    private final TurnJournal journal;
    private final InputGuard guard;
    private final ToolRegistry registry;
    private final List<AgentTool.History> reusable;

    StepContext(ConversationMapper mapper, WorkAccess works, SessionAccess chats,
                ConversationContext conversationContext, MemoryTools memoryTools, AudienceDraft drafts,
                ChannelMapper channel, TurnJournal journal, InputGuard guard, ToolRegistry registry, List<AgentTool.History> reusable) {
        this.mapper = mapper;
        this.works = works;
        this.chats = chats;
        this.conversationContext = conversationContext;
        this.memoryTools = memoryTools;
        this.drafts = drafts;
        this.channel = channel;
        this.journal = journal;
        this.guard = guard;
        this.registry = registry;
        this.reusable = reusable;
    }

    @Transactional
    public Optional<Step> prepare(Turn work, Map<UUID, Exchange> exchanges) {
        journal.lock(work.conversationId());
        if (!mapper.isRunning(work.turnId())) {
            return Optional.empty();
        }
        if (!chats.available(work.conversationId())) {
            journal.endTurn(work.turnId(), "CANCELLED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }
        long cutoff = mapper.lastMessageSequence(work.conversationId());
        var access = mapper.toolAccess(work.conversationId());
        String entry = works.entry(work.conversationId());
        var worker = works.worker(work.conversationId());
        if ("WORKER".equals(entry) != worker.isPresent()
                || worker.filter(item -> !item.state().equals("ACTIVE") || !guard.validGrant(item) || !channel.readingCurrent(item.workerId())).isPresent()) {
            journal.endTurn(work.turnId(), "CANCELLED", "WORK_ACCESS_CHANGED");
            return Optional.empty();
        }
        boolean ownerChannel = channel.ownerIngress(work.turnId());
        boolean external = "EXTERNAL".equals(entry);
        if ((ownerChannel && !channel.ownerTurnAllowed(work.turnId()))
                || (external && !guard.externalInputCurrent(work))) {
            journal.endTurn(work.turnId(), "CANCELLED", "EXTERNAL_ACCESS_CHANGED");
            return Optional.empty();
        }
        var scope = new AgentTool.Scope(work, entry, access.version(), ownerChannel, access.allowed(),
                mapper.hasQueuedTurn(work.conversationId()));
        var available = registry.snapshot(scope);
        List<Definition> definitions = available.definitions();
        var required = Set.copyOf(mapper.listRequiredToolResults(work.turnId()));
        boolean includeHistory = access.allowed() && !reusable.isEmpty();
        boolean needHistory = includeHistory || !required.isEmpty();
        var history = needHistory ? mapper.listTools(List.of(work.conversationId())) : List.<ToolRow>of();
        var priorCalls = exchanges.isEmpty() ? List.<ToolRow>of()
                : needHistory ? history.stream().filter(row -> row.turnId().equals(work.turnId())).toList()
                : mapper.listTurnTools(work.turnId());
        // A private receipt may be followed by more private reads or a reply to this audience only.
        var privateReads = available.tools().values().stream()
                .filter(t -> t.policy() == AgentTool.Policy.PRIVATE_READ).map(AgentTool::definition).toList();
        if (!privateReads.isEmpty() && priorCalls.stream().anyMatch(row -> "SUCCEEDED".equals(row.state())
                && privateReads.stream().anyMatch(def -> def.name().equals(row.tool())))) {
            definitions = privateReads;
        }
        List<Message> context = mapper.listModelContext(work.conversationId(), work.turnId(), cutoff);
        var facts = new java.util.ArrayList<ToolProgress>();
        if (includeHistory) {
            chats.inheritedFacts(work.conversationId()).stream()
                    .filter(row -> reusable.stream().anyMatch(r -> r.inheritable(work.owner(), row.tool())))
                    .map(journal::progress).forEach(facts::add);
            history.stream()
                    .filter(row -> (reusable.stream().anyMatch(r -> r.inheritable(work.owner(), row.tool())) || HistorySources.SOURCE_TOOL.equals(row.tool())) && !row.turnId().equals(work.turnId()))
                    .filter(row -> row.accessVersion() == access.version())
                    .filter(row -> row.state().equals("SUCCEEDED") || row.state().equals("UNKNOWN"))
                    .map(journal::progress).filter(fact -> sourceStillVisible(fact, context)).forEach(facts::add);
        }
        // Check candidate receipts together. Request admission and dispatch recheck the selected ones.
        var recovered = work.resumedFrom() == null ? List.<ToolRow>of() : mapper.recoveryTools(work.turnId());
        var referenced = new LinkedHashSet<>(required);
        recovered.forEach(row -> referenced.add(row.operationId()));
        priorCalls.stream().filter(this::memoryWrite).forEach(row -> referenced.add(row.operationId()));
        for (var exchange : exchanges.values()) {
            if (exchange.accessVersion() == access.version()) referenced.addAll(exchange.operations());
        }
        var stale = guard.staleOperations(work, referenced);
        var usedOperations = new LinkedHashSet<UUID>();
        facts.forEach(fact -> usedOperations.add(fact.operationId()));
        // Only an explicit selection can bring a private receipt into a later turn.
        if (!required.isEmpty()) {
            for (var row : history) {
                if (required.contains(row.operationId()) && isMemoryOperation(row.tool()) && "SUCCEEDED".equals(row.state())
                        && !stale.contains(row.operationId()) && usedOperations.add(row.operationId()))
                    facts.add(journal.progress(row));
            }
        }
        int remaining = 24_000;
        for (var row : recovered) {
            if (row.accessVersion() != access.version() || stale.contains(row.operationId()) || !usedOperations.add(row.operationId())) continue;
            if (row.receipt() != null && row.receipt().length() <= remaining) {
                facts.add(journal.progress(row));
                remaining -= row.receipt().length();
            } else {
                facts.add(new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), row.state(), row.reason(), null));
            }
        }
        // The channel grant can disappear without changing the private tool version.
        if (external && priorCalls.stream().anyMatch(row -> "SUCCEEDED".equals(row.state())
                && !available.tools().containsKey(row.tool()))) {
            journal.endTurn(work.turnId(), "CANCELLED", "EXTERNAL_ACCESS_CHANGED");
            return Optional.empty();
        }
        var nativeReplies = new HashMap<UUID, Input>();
        var pending = new HashMap<>(exchanges);
        pending.values().removeIf(exchange -> exchange.accessVersion() != access.version()
                || !Collections.disjoint(stale, exchange.operations()));
        for (Message message : context) {
            var exchange = pending.remove(message.id());
            if (exchange != null) {
                nativeReplies.put(message.id(), exchange.input());
                usedOperations.addAll(exchange.operations());
            }
        }
        // Never ask for another decision from a prefix missing a valid tool exchange.
        if (pending.values().stream().anyMatch(exchange -> !exchange.operations().isEmpty())) {
            journal.endTurn(work.turnId(), "FAILED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }
        // A mutation may outlive a revoked read in the same exchange.
        for (var row : priorCalls) {
            if (memoryWrite(row) && !stale.contains(row.operationId()) && usedOperations.add(row.operationId()))
                facts.add(journal.progress(row));
        }
        if (!usedOperations.containsAll(required)) {
            journal.endTurn(work.turnId(), "FAILED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }

        long replySequence = mapper.nextMessageSequence(work.conversationId());
        Message assistant = mapper.insertMessage(UUID.randomUUID(), work.conversationId(), work.turnId(),
                replySequence, "assistant", null, "");
        return Optional.of(new Step(0, 0, cutoff, context, assistant, Turn.Inputs.EMPTY, definitions, access.version(), List.copyOf(facts),
                Map.copyOf(nativeReplies), Map.copyOf(mapper.listInterruptedTurns(work.conversationId())), List.copyOf(usedOperations),
                conversationContext.capture(scope, worker, available)));
    }

    public List<UUID> recoveryCandidates(Turn work,Step step) {
        return step.declared("resume_turn").isPresent() ? mapper.recoveryCandidates(work.turnId()) : List.of();
    }

    private boolean memoryWrite(ToolRow row) {
        return "SUCCEEDED".equals(row.state()) && memoryTools.handles(row.tool())
                && !MemoryTools.READS.contains(row.tool());
    }

    private boolean sourceStillVisible(ToolProgress fact, List<Message> context) {
        if (!HistorySources.SOURCE_TOOL.equals(fact.tool())) return true;
        if (fact.receipt() == null) return false;
        String source = fact.receipt().path("messageId").asString("");
        return context.stream().anyMatch(message -> message.id().toString().equals(source)
                && message.text().equals(fact.receipt().path("text").asString("")));
    }

    public Set<UUID> steeredReplies(Turn work) {
        return Set.copyOf(mapper.listSteeredReplies(work.conversationId()));
    }

    private boolean isMemoryOperation(String name) {
        return memoryTools.handles(name) || drafts.handles(name);
    }
}
