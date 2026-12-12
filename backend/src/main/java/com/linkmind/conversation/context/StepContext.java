package com.linkmind.conversation.context;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.ToolRegistry;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.memory.MemoryTools;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.SessionAccess;
import com.linkmind.conversation.turn.Turn.NativeUse;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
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
    public Optional<Step> prepare(Turn work, Map<UUID, NativeUse> nativeUses) {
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
        var priorCalls = nativeUses.isEmpty() ? List.<ToolRow>of()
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
        // Only an explicit selection can bring a private receipt into a later turn.
        if (!required.isEmpty()) {
            history.stream()
                    .filter(row -> required.contains(row.operationId()) && isMemoryOperation(row.tool()))
                    .filter(row -> "SUCCEEDED".equals(row.state()) && guard.currentOperations(work, List.of(row.operationId())))
                    .map(journal::progress).forEach(facts::add);
        }
        if (work.resumedFrom() != null) {
            int remaining = 24000;
            for (UUID source : mapper.recoverySources(work.turnId())) {
                var reads = Set.copyOf(mapper.recoverableReads(source));
                for (var row : mapper.listTurnTools(source).reversed()) {
                    if (row.accessVersion()!=access.version() || facts.stream().anyMatch(f -> f.operationId().equals(row.operationId()))) continue;
                    if (!guard.currentOperations(work,List.of(row.operationId()))) continue;
                    if (reads.contains(row.operationId()) && row.receipt().length()<=remaining) {
                        facts.add(journal.progress(row));
                        remaining-=row.receipt().length();
                    } else if ("UNKNOWN".equals(row.state()) || "DISPATCHED".equals(row.state())
                            || "SUCCEEDED".equals(row.state()) || "FAILED".equals(row.state())) {
                        facts.add(new ToolProgress(row.operationId(),row.turnId(),row.step(),row.tool(),row.state(),row.reason(),null));
                    }
                }
            }
        }
        var usedOperations = new LinkedHashSet<UUID>();
        facts.forEach(fact -> usedOperations.add(fact.operationId()));
        var nativeReplies = new HashSet<UUID>();
        var referenced=context.stream().map(m->nativeUses.get(m.id())).filter(java.util.Objects::nonNull)
                .filter(u->u.accessVersion()==access.version()).flatMap(u->u.operations().stream()).distinct().toList();
        boolean allCurrent=guard.currentOperations(work,referenced);
        for (Message message : context) {
            NativeUse use = nativeUses.get(message.id());
            if (use != null && use.accessVersion() == access.version()
                    && (allCurrent || guard.currentOperations(work, use.operations()))) {
                nativeReplies.add(message.id());
                if (use.includesReceipt()) {
                    usedOperations.addAll(use.operations());
                }
            }
        }
        // A successful mutation can invalidate the read that prompted it. In that case
        // the native exchange is gone, but its independently valid commit receipt survives.
        for (ToolRow row : priorCalls) {
            if (!usedOperations.contains(row.operationId()) && currentMemoryWrite(work, row)) {
                facts.add(journal.progress(row));
                usedOperations.add(row.operationId());
            }
        }
        if (!usedOperations.containsAll(required)) {
            journal.endTurn(work.turnId(), "FAILED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }

        long replySequence = mapper.nextMessageSequence(work.conversationId());
        Message assistant = mapper.insertMessage(UUID.randomUUID(), work.conversationId(), work.turnId(),
                replySequence, "assistant", null, "");
        return Optional.of(new Step(0, 0, cutoff, context, assistant, Turn.Inputs.EMPTY, definitions, access.version(), List.copyOf(facts),
                Set.copyOf(nativeReplies), Set.copyOf(mapper.listInterruptedTurns(work.conversationId())), List.copyOf(usedOperations),
                conversationContext.capture(scope, worker, available)));
    }

    public List<UUID> recoveryCandidates(Turn work,Step step) {
        return step.declared("resume_turn").isPresent() ? mapper.recoveryCandidates(work.turnId()) : List.of();
    }

    private boolean currentMemoryWrite(Turn work, ToolRow row) {
        return "SUCCEEDED".equals(row.state()) && memoryTools.handles(row.tool())
                && !MemoryTools.READS.contains(row.tool()) && guard.currentOperations(work, List.of(row.operationId()));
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
