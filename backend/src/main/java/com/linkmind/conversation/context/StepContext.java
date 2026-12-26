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
import com.linkmind.model.ModelClient.Input;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public record StepContext(ConversationMapper mapper, WorkAccess works, SessionAccess chats,
                          ConversationContext conversationContext, MemoryTools memoryTools, AudienceDraft drafts,
                          ChannelMapper channel, TurnJournal journal, InputGuard guard, ToolRegistry registry,
                          List<AgentTool.History> reusable, TransactionTemplate tx) {
    public Optional<Step> prepare(Turn work, Map<UUID, Exchange> exchanges) {
        return tx.execute(status -> prepareLocked(work, exchanges));
    }

    private Optional<Step> prepareLocked(Turn work, Map<UUID, Exchange> exchanges) {
        journal.lock(work.conversationId());
        var access = mapper.turnAccess(work);
        if (access == null || access.cursor() == null) return Optional.empty();
        if (!access.available()) {
            journal.endTurn(work.turnId(), "CANCELLED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }
        long cutoff = access.cutoff();
        var scope = access.scope(work);
        String entry = scope.entry();
        var worker = works.worker(work.conversationId());
        if ("WORKER".equals(entry) != worker.isPresent()
                || worker.filter(item -> !item.state().equals("ACTIVE") || !guard.validGrant(item) || !channel.readingCurrent(item.workerId())).isPresent()) {
            journal.endTurn(work.turnId(), "CANCELLED", "WORK_ACCESS_CHANGED");
            return Optional.empty();
        }
        if (worker.isPresent()) {
            var reason=guard.triggerDenial(work.turnId());
            if (reason!=null) {
                journal.endTurn(work.turnId(),"CANCELLED",reason);
                return Optional.empty();
            }
        }
        boolean external = "EXTERNAL".equals(entry);
        if ((scope.ownerIngress() && !channel.ownerTurnAllowed(work.turnId()))
                || (external && !guard.externalInputCurrent(work))) {
            journal.endTurn(work.turnId(), "CANCELLED", "EXTERNAL_ACCESS_CHANGED");
            return Optional.empty();
        }
        var available = external && guard.localAudience(work).isPresent()
                ? new ToolRegistry.Snapshot(Map.of()) : registry.snapshot(scope);
        var required = Set.copyOf(mapper.listRequiredToolResults(work.turnId()));
        boolean includeHistory = access.allowed() && !reusable.isEmpty();
        var history = includeHistory ? mapper.listTools(List.of(work.conversationId()))
                : required.isEmpty() ? List.<ToolRow>of() : mapper.selectedTools(work.conversationId(), required);
        var priorCalls = exchanges.isEmpty() ? List.<ToolRow>of()
                : includeHistory ? history.stream().filter(row -> row.turnId().equals(work.turnId())).toList()
                : mapper.listTurnTools(work.turnId());
        // The channel grant can disappear without changing the private tool version.
        if (external && priorCalls.stream().anyMatch(row -> "SUCCEEDED".equals(row.state())
                && !available.tools().containsKey(row.tool()))) {
            journal.endTurn(work.turnId(), "CANCELLED", "EXTERNAL_ACCESS_CHANGED");
            return Optional.empty();
        }
        var tools = available.after(priorCalls.stream().filter(row -> "SUCCEEDED".equals(row.state()))
                .map(ToolRow::tool).toList());
        var messages = mapper.listModelContext(work.conversationId(), work.turnId(), cutoff);
        for (var boundary : conversationContext.protections()) messages = boundary.visible(scope, messages);
        List<Message> context = messages;
        var facts = new java.util.ArrayList<ToolProgress>();
        if (includeHistory) {
            chats.inheritedFacts(work.conversationId()).stream()
                    .filter(row -> conversationContext.reusable(row.tool(), row.definitionVersion()))
                    .filter(row -> reusable.stream().anyMatch(r -> r.inheritable(work.owner(), row.tool())))
                    .map(journal::progress).forEach(facts::add);
            history.stream()
                    .filter(row -> conversationContext.reusable(row.tool(), row.definitionVersion()))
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
        for (var row : history) {
            if (required.contains(row.operationId()) && isMemoryOperation(row.tool()) && "SUCCEEDED".equals(row.state())
                    && !stale.contains(row.operationId()) && usedOperations.add(row.operationId()))
                facts.add(journal.progress(row));
        }
        int remaining = 24_000;
        for (var row : recovered) {
            if (!conversationContext.reusable(row.tool(), row.definitionVersion())) continue;
            if (row.accessVersion() != access.version() || stale.contains(row.operationId()) || !usedOperations.add(row.operationId())) continue;
            if (row.receipt() != null && row.receipt().length() <= remaining) {
                facts.add(journal.progress(row));
                remaining -= row.receipt().length();
            } else {
                facts.add(new ToolProgress(row.operationId(), row.turnId(), row.step(), row.tool(), row.state(), row.reason(), null));
            }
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
        // A committed write can invalidate the read behind its own proposal. Keep only the
        // revalidated receipt, never the now-hidden proposal or the read it depended on.
        for (var row : priorCalls) {
            if (memoryWrite(row) && row.accessVersion() == access.version()
                    && !stale.contains(row.operationId()) && usedOperations.add(row.operationId()))
                facts.add(journal.progress(row));
        }
        if (!usedOperations.containsAll(required)
                || pending.values().stream().anyMatch(exchange -> !usedOperations.containsAll(exchange.operations()))) {
            journal.endTurn(work.turnId(), "FAILED", "MATERIAL_UNAVAILABLE");
            return Optional.empty();
        }

        var audience = conversationContext.capture(scope, worker, tools);
        return Optional.of(new Step(0, 0, cutoff, context, mapper.newReply(work), Turn.Inputs.EMPTY,
                audience.tools().definitions(), List.copyOf(facts), Map.copyOf(nativeReplies),
                Map.copyOf(mapper.listInterruptedTurns(work.conversationId())), List.copyOf(usedOperations), audience));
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
