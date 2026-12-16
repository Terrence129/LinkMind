package com.linkmind.conversation.memory;

import com.linkmind.agent.tool.AgentTool.Call;
import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.ModelRequests;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.model.ModelClient.Input;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.linkmind.conversation.turn.TurnJournal.redacted;

@Service
public class MemoryOperations {
    private final TurnJournal journal;
    private final InputGuard guard;
    private final ModelRequests requestsLog;
    private final MemoryService memory;
    private final MemoryTools memoryTools;
    private final ConversationMemoryMapper dependencies;
    private final ConversationMapper mapper;
    private final WorkAccess works;
    private final ChannelMapper channel;
    private final AudienceDraft drafts;
    private final DreamingJobs dreaming;
    private final ObjectMapper json;

    MemoryOperations(TurnJournal journal, InputGuard guard, ModelRequests requestsLog, MemoryService memory, MemoryTools memoryTools,
            ConversationMemoryMapper dependencies, ConversationMapper mapper, WorkAccess works,
            ChannelMapper channel, AudienceDraft drafts, DreamingJobs dreaming,
            ObjectMapper json) {
        this.journal = journal;
        this.guard = guard;
        this.requestsLog = requestsLog;
        this.memory = memory;
        this.memoryTools = memoryTools;
        this.dependencies = dependencies;
        this.mapper = mapper;
        this.works = works;
        this.channel = channel;
        this.drafts = drafts;
        this.dreaming = dreaming;
        this.json = json;
    }

    private boolean canWrite(Step step) {
        return step.definitions().stream().anyMatch(d -> d.name().equals("memory_save"));
    }

    public Optional<String> sourceClock(Turn work, Step step, List<UUID> ids) {
        return canWrite(step) ? Optional.of(memory.sourceClock(work.owner(), work.turnId(), ids)) : Optional.empty();
    }

    public void contribute(Turn work, Step step, List<Input> base) {
        if (canWrite(step)) {
            base.add(new Input("system", """
                    Recall only missing context. Clarify consequential uncertainty.
                    Report a lasting change only when a successful receipt or a fresh read confirms that exact change.
                    Distinguish separate facts from an established connection. Ask for missing evidence only when needed.
                    quoteSpeaker identifies who supplied each quote (owner = user, assistant = you), not who it concerns.
                    Preserve independent relationships when correcting a detail. Do not infer authorship from a shared profile.
                    Change memory here only on request. Preserve language, scope, dates and uncertainty.
                    """));
            String selectedReader = drafts.selectedReader(work, step);
            if (!selectedReader.isEmpty()) base.add(new Input("system", selectedReader));
            var sources = step.context().stream().filter(m -> m.turnId().equals(work.turnId()) && m.role().equals("user"))
                    .map(Message::id).toList();
            base.add(new Input("system", memory.sourceClock(work.owner(), work.turnId(), sources)));
        }
    }

    public Map<UUID,List<String>> citedText(Step step) {
        var replies = new java.util.HashMap<UUID,String>();
        for (Message message : step.context()) {
            if (message.role().equals("assistant") && !message.text().isEmpty()) replies.put(message.id(),message.text());
        }
        if (replies.isEmpty()) return Map.of();
        var byMessage = new java.util.HashMap<UUID,Set<String>>();
        for (var citation : dependencies.citedText(json.writeValueAsString(replies.keySet()))) {
            var matches = byMessage.computeIfAbsent(citation.messageId(), ignored -> new HashSet<>());
            collectSharedText(replies.get(citation.messageId()),citation.text(),matches);
        }
        var result = new java.util.HashMap<UUID,List<String>>();
        byMessage.forEach((id, matches) -> {
            var selected = new java.util.ArrayList<String>();
            matches.stream().sorted(java.util.Comparator.comparingInt(String::length).reversed()
                    .thenComparing(java.util.Comparator.naturalOrder())).forEach(match -> {
                if (selected.size() < 8 && selected.stream().noneMatch(s -> s.contains(match))) selected.add(match);
            });
            if (!selected.isEmpty()) result.put(id,selected);
        });
        return result;
    }

    // Cite literal runs at Unicode word boundaries in both the admitted answer and its actual
    // tool response. Optional structured fields are not needed and no unseen text is projected.
    private static void collectSharedText(String reply, String evidence, Set<String> matches) {
        var words = java.text.BreakIterator.getWordInstance(java.util.Locale.ROOT);
        words.setText(evidence);
        int start = words.first();
        while (start < evidence.length()) {
            int next = words.following(start);
            int end = next;
            int lastMatch = start;
            while (end != java.text.BreakIterator.DONE && end - start <= 500
                    && reply.contains(evidence.substring(start,end))) {
                lastMatch = end;
                end = words.next();
            }
            if (lastMatch > start) {
                String shared = evidence.substring(start,lastMatch).strip();
                if (shared.length() >= 4 && shared.codePoints().anyMatch(Character::isLetterOrDigit)) matches.add(shared);
            }
            start = Math.max(next,lastMatch);
        }
    }

    @Transactional
    public ToolProgress deliverPassage(Turn work, Step step, String callId, JsonNode args, Supplier<String> budgetStop) {
        journal.lock(work.conversationId());
        var row=mapper.findTool(work.turnId(),callId).orElseThrow();
        String denial=guard.toolDenial(work, step, row, budgetStop.get(), true);
        if (!"PROPOSED".equals(row.state())) return denial==null ? journal.progress(row) : redacted(row,denial);
        if (denial!=null) return journal.settle(row,new Outcome("SKIPPED",denial,null));
        if (args.hasNonNull("itemId") || args.hasNonNull("revision")) {
            memory.lockVersion(work.owner());
            var visible = new HashSet<>(step.inputs().messages());
            visible.retainAll(step.nativeReplies().keySet());
            String value=args.path("passage").asString("");
            java.time.LocalDate asOf;
            try { asOf=java.time.LocalDate.parse(args.path("asOf").asString("")); }
            catch (java.time.DateTimeException invalid) {
                return journal.settle(row,new Outcome("FAILED","TARGET_DATE_REQUIRED",null));
            }
            if (visible.isEmpty() || value.isBlank() || value.length()>2000 || !args.path("revision").isIntegralNumber()
                    || !args.path("before").isString() || !args.path("before").asString().isEmpty()
                    || !args.path("after").isString() || !args.path("after").asString().isEmpty()
                    || !dependencies.visibleRevisionValue(work.turnId(),json.writeValueAsString(visible),json.writeValueAsString(step.operations()),
                        args.path("itemId").asString(""),args.path("revision").asInt(),args.path("sourceId").asString(""),asOf,value))
                return journal.settle(row,new Outcome("FAILED","INVALID_SOURCE_SELECTION",null));
            denial=guard.toolDenial(work, step, row, budgetStop.get(), true);
            if (denial!=null) return journal.settle(row,new Outcome("SKIPPED",denial,null));
            if (mapper.toolAccess(work.conversationId()).version()!=step.accessVersion())
                return journal.settle(row,new Outcome("SKIPPED","TOOL_ACCESS_CHANGED",null));
            if (!mapper.replyEmpty(step.assistant().id())) return journal.settle(row,new Outcome("FAILED","REPLY_ALREADY_STARTED",null));
            if (!requestsLog.delta(work,step,value)) return journal.settle(row,new Outcome("SKIPPED","NEW_INPUT",null));
            return journal.settle(row,new Outcome("SUCCEEDED",null,json.createObjectNode()
                    .put("itemId",args.path("itemId").asString()).put("revision",args.path("revision").asInt())));
        }
        var visible=step.inputs().messages();
        var candidates=step.context().stream().filter(m -> visible.contains(m.id()) && work.turnId().equals(m.turnId())
                && "user".equals(m.role()) && (!args.hasNonNull("sourceId") || m.id().toString().equals(args.path("sourceId").asString()))).toList();
        if (candidates.size()!=1 || !args.path("before").isString() || !args.path("after").isString())
            return journal.settle(row,new Outcome("FAILED","INVALID_SOURCE_SELECTION",null));
        var selected=candidates.getFirst();
        var passage=VerbatimReply.extract(selected.text(),args.path("passage").asString(""),
                args.path("before").asString(),args.path("after").asString());
        if (passage.isEmpty()) return journal.settle(row,new Outcome("FAILED","AMBIGUOUS_SOURCE_SELECTION",null));
        if (!mapper.replyEmpty(step.assistant().id()))
            return journal.settle(row,new Outcome("FAILED","REPLY_ALREADY_STARTED",null));
        if (!requestsLog.delta(work,step,passage.get())) return journal.settle(row,new Outcome("SKIPPED","NEW_INPUT",null));
        return journal.settle(row,new Outcome("SUCCEEDED",null,json.createObjectNode().put("sourceId",selected.id().toString())));
    }

    private JsonNode memoryArguments(Turn work,Step step,ToolRow row,JsonNode arguments) {
        var args = memoryTools.arguments(row.tool(), arguments);
        if (!MemoryTools.READS.contains(row.tool()) && !Set.of("memory_forget", "memory_revoke_source", "memory_import_stop").contains(row.tool()) && args.isObject()) {
            var selected = step.inputs().messages();
            var sources = step.context().stream().filter(m -> selected.contains(m.id()) && m.role().equals("user")
                    && m.turnId().equals(work.turnId())).map(m -> m.id().toString()).toList();
            if (!args.has("sourceId") && sources.size() == 1) {
                ((tools.jackson.databind.node.ObjectNode)args).put("sourceId", sources.getFirst());
            }
            if (!sources.contains(args.path("sourceId").asString("")))
                return null;
        }
        return args;
    }

    @Transactional
    public ToolProgress executeMemory(Turn work, Step step, String callId, JsonNode arguments, Supplier<String> budgetStop) {
        guard.lockToolScope(work);
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        return executeMemoryRow(work, step, row, arguments, budgetStop, () -> guard.materialsCurrent(work, step));
    }

    /** Called after a failed read transaction has rolled back. Keep successful siblings usable. */
    @Transactional
    public ToolProgress failedMemoryRead(Turn work,String callId) {
        journal.lock(work.conversationId());
        var row=mapper.findTool(work.turnId(),callId).orElseThrow();
        if (!MemoryTools.READS.contains(row.tool())) throw new IllegalArgumentException("Expected a read operation");
        return "PROPOSED".equals(row.state()) ? journal.settle(row,new Outcome("FAILED","MEMORY_READ_UNAVAILABLE",null)) : journal.progress(row);
    }

    @Transactional
    public List<ToolProgress> executeForgetBatch(Turn work, Step step, List<Call> calls,
                                                Supplier<String> budgetStop) {
        guard.lockToolScope(work);
        memory.lockVersion(work.owner());
        var rows = calls.stream().map(call -> mapper.findTool(work.turnId(),call.id()).orElseThrow()).toList();
        for (var row : rows) {
            if (row.step() != step.number() || !row.tool().equals("memory_forget"))
                throw new IllegalArgumentException("Expected forget proposals from the same model response");
        }
        // The conversation and owner locks keep the admission snapshot stable against other writers.
        // A successful forget in this transaction can itself invalidate that shared input.
        boolean admitted = guard.callInputsCurrent(work, step);
        var results = new java.util.ArrayList<ToolProgress>(calls.size());
        for (int i = 0; i < calls.size(); i++)
            results.add(executeMemoryRow(work,step,rows.get(i),calls.get(i).arguments(),budgetStop,() -> admitted));
        return results;
    }

    private ToolProgress executeMemoryRow(Turn work, Step step, ToolRow row, JsonNode arguments,
            Supplier<String> budgetStop, java.util.function.BooleanSupplier materialCurrent) {
        String denial = guard.toolDenial(work, step, row, budgetStop.get(), !MemoryTools.READS.contains(row.tool()), materialCurrent);
        if (!"PROPOSED".equals(row.state())) {
            return denial == null && guard.currentOperations(work, List.of(row.operationId())) ? journal.progress(row) : redacted(row,"MATERIAL_UNAVAILABLE");
        }
        if (denial != null) return journal.settle(row, new Outcome("SKIPPED", denial, null));
        if (work.resumedFrom() != null && !MemoryTools.READS.contains(row.tool())
                && works.origin(work.turnId(), step.number()).isEmpty()) {
            var prior = mapper.originalWrite(work.turnId(), row);
            if (prior.isPresent() && guard.currentOperations(work, List.of(prior.get())))
                return journal.settle(row, new Outcome("SUCCEEDED", null, json.createObjectNode()
                    .put("originalOperationId", prior.get().toString()).put("status", "ALREADY_COMMITTED")));
            return journal.settle(row, new Outcome("SKIPPED","RECOVERY_REQUIRES_ORIGINAL_OPERATION",null));
        }
        if (!MemoryTools.READS.contains(row.tool()) && !dependencies.hasUserInstruction(work.turnId(), json.writeValueAsString(step.inputs().messages()))) {
            return journal.settle(row, new Outcome("SKIPPED", "MEMORY_SOURCE_REQUIRED", null));
        }
        if (MemoryTools.invalidStatement(row.tool(), arguments)) {
            var failure = json.createObjectNode().put("status", "INVALID").put("instruction",
                    "Supply statement and quote directly in the JSON object.");
            return journal.settle(row, new Outcome("FAILED", "INVALID", failure));
        }
        long before = memory.version(work.owner());
        var args=memoryArguments(work,step,row,arguments);
        if (args==null) return journal.settle(row,new Outcome("SKIPPED","MEMORY_SOURCE_REQUIRED",
                json.createObjectNode().put("status","MEMORY_SOURCE_REQUIRED").put("instruction",
                        "Nothing was saved. Only the current user input can support this write. Do not retry with historical source IDs.")));
        if (!args.isObject()) return journal.settle(row,new Outcome("FAILED","INVALID",null));
        if (Set.of("memory_import","memory_import_status","memory_import_stop").contains(row.tool())) {
            JsonNode result;
            try {
                var importId=args.hasNonNull("importId") ? UUID.fromString(args.path("importId").asString()) : null;
                result=switch (row.tool()) {
                    case "memory_import" -> dreaming.startImport(work.owner(),work.turnId(),
                            UUID.fromString(args.path("sourceId").asString()),row.operationId());
                    case "memory_import_status" -> importId==null ? dreaming.recent(work.owner(),false)
                            : dreaming.receipt(work.owner(),importId);
                    default -> importId==null ? dreaming.recent(work.owner(),true) : dreaming.stopImport(work.owner(),importId);
                };
            } catch (IllegalArgumentException invalid) {
                result=json.createObjectNode().put("status","INVALID");
            }
            String status=result.path("status").asString();
            boolean ok=Set.of("PROCESSING","COMPLETED","STOPPED","FAILED","SUCCEEDED","SELECTION_REQUIRED").contains(status);
            // The durable tool receipt is an import reference. Live results are fetched for each status request.
            if ("memory_import".equals(row.tool()) && ok) {
                result=json.createObjectNode().put("status",status).put("importId",result.path("importId").asString());
            }
            dependencies.markTool(row.operationId(),before,null);
            return journal.settle(row,new Outcome(ok ? "SUCCEEDED" : "FAILED",ok ? null : status,result));
        }
        java.util.function.BooleanSupplier mayRetry = () -> guard.toolDenial(work, step, row, budgetStop.get(), !MemoryTools.READS.contains(row.tool()), materialCurrent) == null;
        boolean writing=Set.of("memory_save","memory_revise").contains(row.tool());
        var transaction=org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus();
        Object checkpoint=writing ? transaction.createSavepoint() : null;
        JsonNode receipt;
        if ("EXTERNAL".equals(works.entry(work.conversationId()))) {
            receipt = channel.groupMemoryFeed(work.turnId())
                    .map(feed -> memory.readForGroup(work.owner(), feed, work.turnId(), row.tool(), args, mayRetry))
                    .orElseGet(() -> json.createObjectNode().put("status", "NOT_AVAILABLE"));
        } else {
            receipt = memory.execute(work.owner(), work.conversationId(), work.turnId(), row.operationId(),
                    row.tool(), args, mayRetry);
        }
        String status = receipt.path("status").asString("FAILED");
        boolean success = "SUCCEEDED".equals(status);
        if (success && writing) {
            var item = UUID.fromString(receipt.path("itemId").asString());
            int revision = receipt.path("revision").asInt();
            if (!args.path("quote").asString("").contains(args.path("statement").asString("")))
                dependencies.recordRevisionOrigins(work.owner(),item,revision,json.writeValueAsString(
                        java.util.stream.Stream.concat(step.inputs().messages().stream(),
                                java.util.stream.Stream.of(step.assistant().id())).toList()),
                        json.writeValueAsString(step.operations()));
            if (memory.published(work.owner(),item,revision)) {
                dreaming.enqueueOrganization(work.owner(),work.turnId(),item,revision);
            } else {
                transaction.rollbackToSavepoint(checkpoint);
                success=false;
                status="NOT_AVAILABLE";
                receipt=json.createObjectNode().put("status",status);
            }
        }
        if (writing) transaction.releaseSavepoint(checkpoint);
        if (!success && "NOT_AVAILABLE".equals(status) && receipt instanceof tools.jackson.databind.node.ObjectNode rejected
                && Set.of("memory_save","memory_revise").contains(row.tool()) && !rejected.has("instruction"))
            rejected.put("instruction","Not saved. No eligible evidence for this operation. Do not retry the same change this turn or infer an outage.");
        long version = MemoryTools.READS.contains(row.tool()) ? before : memory.version(work.owner());
        var window = receipt.path("revisionWindow");
        dependencies.markTool(row.operationId(), version, "requested".equals(window.path("basis").asString("")) ? window.toString() : null);
        return journal.settle(row, new Outcome(success ? "SUCCEEDED" : "FAILED", success ? null : status, receipt));
    }

    /** A structured composer submission explicitly requests a local deliverable.
     * Record its origin separately when the private model has finished without producing it. */
    @Transactional
    public Optional<String> admitSelectedDraft(Turn work, Step step, UUID message, UUID audience) {
        journal.lock(work.conversationId());
        if (drafts.selection(work,step).filter(s->s.messageId().equals(message) && s.id().equals(audience)).isEmpty()) return Optional.empty();
        var rows=mapper.listTurnTools(work.turnId());
        if (rows.stream().filter(t->t.tool().equals("compose_draft") && t.state().equals("SUCCEEDED"))
                .anyMatch(t->message.toString().equals(json.readTree(t.receipt()).path("selectedMessageId").asString("")))) return Optional.empty();
        String callId="selected-draft/"+UUID.randomUUID();
        int index=rows.stream().filter(t->t.step()==step.number()).mapToInt(ToolRow::batchIndex).max().orElse(-1)+1;
        mapper.insertTools(List.of(new ToolRow(work.conversationId(), UUID.randomUUID(),work.turnId(),step.number(),index,callId,"compose_draft",
                1,step.accessVersion(),message.toString(),"PROPOSED",null,null)));
        return Optional.of(callId);
    }

    @Transactional
    public ToolProgress beginDraft(Turn work, Step step, String callId, String stop) {
        journal.lock(work.conversationId());
        ToolRow row = mapper.findTool(work.turnId(),callId).orElseThrow();
        String denial = guard.toolDenial(work, step, row, stop, true);
        if (denial != null || works.entry(work.conversationId()).equals("WORKER")) return row.state().equals("PROPOSED")
                ? journal.settle(row,new Outcome("SKIPPED",denial == null ? "WORK_ACCESS_CHANGED" : denial,null)) : redacted(row,"MATERIAL_UNAVAILABLE");
        if (!row.state().equals("PROPOSED")) return redacted(row,"ALREADY_PROCESSED");
        dependencies.markTool(row.operationId(), memory.version(work.owner()), null);
        return journal.progress(mapper.dispatchTool(row.operationId()).orElseThrow());
    }

    @Transactional
    public ToolProgress finishDraft(Turn work, Step step, String callId, JsonNode receipt) {
        journal.lock(work.conversationId());
        ToolRow row = mapper.findTool(work.turnId(),callId).orElseThrow();
        if (guard.toolDenial(work, step, row, null, true) != null || !guard.currentOperations(work,List.of(row.operationId())))
            return journal.settle(row,new Outcome("SKIPPED","MATERIAL_UNAVAILABLE",null));
        String error = receipt.path("error").asString(null);
        return journal.settle(row, new Outcome(error == null ? "SUCCEEDED" : "FAILED", error, receipt));
    }
}
