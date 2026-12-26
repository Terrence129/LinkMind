package com.linkmind.conversation.session;

import com.linkmind.channel.archive.ArchiveTools;
import com.linkmind.connector.execution.ConnectorTools;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.memory.ConversationMemoryMapper;
import com.linkmind.conversation.memory.MemoryActivity;
import com.linkmind.conversation.memory.MemoryTools;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.session.Session.History;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session.Parent;
import com.linkmind.conversation.turn.Turn.Event;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.web.WebTools;
import com.linkmind.conversation.work.WorkTools;
import com.linkmind.conversation.turn.Turn.TurnView;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.memory.MemoryService;
import com.linkmind.memory.dreaming.DreamingJobs;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
public class ConversationHistory {
    private final MemoryActivity memoryActivity;
    private final DreamingJobs dreaming;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final ChatHistoryMapper chats;
    private final MemoryService memory;
    private final ConversationMemoryMapper dependencies;
    private final TurnJournal journal;
    private final ResultBindings results;
    private final OriginMapper origins;

    ConversationHistory(DreamingJobs dreaming, ConversationMapper mapper, ObjectMapper json, ChatHistoryMapper chats,
                        MemoryService memory, ConversationMemoryMapper dependencies, TurnJournal journal, ResultBindings results,
                        OriginMapper origins) {
        this.origins = origins;
        this.results = results;
        this.dreaming = dreaming;
        this.mapper = mapper;
        this.json = json;
        this.chats = chats;
        this.memory = memory;
        this.dependencies = dependencies;
        this.journal = journal;
        this.memoryActivity = new MemoryActivity(dependencies, json);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Session.WithDisclosure<History> historyPage(String owner, UUID conversationId) {
        return new Session.WithDisclosure<>(history(owner, conversationId), mapper.workDisclosure(conversationId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(String owner, UUID conversationId) {
        Session conversation = journal.ownedConversation(owner, conversationId, false);
        var turns = mapper.listTurns(conversationId);
        var external = turns.stream().filter(t -> "RUNNING".equals(t.state()))
                .map(t -> t.id()).filter(journal.channel()::ownerIngress).findFirst().orElse(null);
        return new History(conversation, mapper.listMessages(conversationId), turns,
                publicProgress(mapper.listTools(List.of(conversationId))), chats.archived(conversationId), chats.parent(conversationId)
                        .map(fork -> new Parent(fork.parentId(), fork.messageId(), fork.cutoff())).orElse(null),
                mapper.listQueue(List.of(conversationId)), mapper.listReasoning(List.of(conversationId), null), external,
                results.links(owner, conversationId, null), origins.capabilities(owner, conversationId, null).orElse(null));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TurnView view(String owner, UUID turnId) {
        Snapshot turn = journal.ownedTurn(owner, turnId);
        return new TurnView(turn, mapper.listReplies(turnId), publicProgress(mapper.listTurnTools(turnId)),
                mapper.listReasoning(List.of(turn.conversationId()), turnId), results.links(owner, turn.conversationId(), turnId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public JsonNode memorySettings(String owner,String view,UUID after,UUID cursor,String filter) {
        return memory.settings(owner,view,after,cursor,filter);
    }

    public JsonNode memoryOverview(String owner,UUID after,UUID topic,UUID entity,int offset,UUID cursor,String filter) {
        return memory.overview(owner,after,topic,entity,offset,cursor,filter);
    }

    public record MemoryCitation(UUID sourceId, String quote, Integer revision, boolean pending,String sourceVersion,Integer startOffset,Integer endOffset) {
        public MemoryCitation(UUID sourceId,String quote,Integer revision,boolean pending) {
            this(sourceId,quote,revision,pending,null,null,null);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<MemoryActivity.Entry> memoryActivity(String owner, UUID turnId) {
        Snapshot turn = journal.ownedTurn(owner, turnId);
        var operations = mapper.listTurnTools(turnId).stream().map(journal::progress).toList();
        var unavailable = unavailableMaterial(operations.stream().filter(memoryActivity::evidenceRead)
                .filter(tool -> hasMemoryMaterial(tool.tool(), tool.receipt())).map(ToolProgress::operationId).toList());
        var writes = memoryActivity.writes(operations, true);
        return operations.stream().flatMap(tool -> memoryActivity.details(owner, turn.conversationId(), tool,
                !unavailable.contains(tool.operationId()), writes.get(tool.operationId())).stream()).toList();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<MemoryCitation> memorySources(String owner, UUID turnId, UUID operation) {
        Snapshot turn=journal.ownedTurn(owner,turnId);
        var row=mapper.listTurnTools(turnId).stream().filter(t->t.operationId().equals(operation)
                && MemoryTools.EVIDENCE_READS.contains(t.tool()) && "SUCCEEDED".equals(t.state()))
                .findFirst().orElseThrow(TurnJournal::notFound);
        if (!dependencies.staleOperations(turn.conversationId(),json.writeValueAsString(List.of(operation))).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.GONE,"这次查询的出处已失效");
        }
        var receipt=json.readTree(row.receipt());
        var citations=new LinkedHashSet<MemoryCitation>();
        for(String section:List.of("revisions","history","pendingReview")) {
            for(JsonNode part:receipt.path(section)) {
                for (JsonNode linked:part.path("laterApplicableRevisions")) {
                    citations.add(new MemoryCitation(UUID.fromString(linked.path("sourceId").asString()),
                            linked.path("quote").asString(),linked.path("revision").asInt(),false));
                    addReviewCitations(turn,linked,false,citations);
                }
                if (part.hasNonNull("sourceId") && part.hasNonNull("quote")) {
                    citations.add(new MemoryCitation(UUID.fromString(part.path("sourceId").asString()),
                            part.path("quote").asString(),part.hasNonNull("revision") ? part.path("revision").asInt() : null,
                            section.equals("pendingReview")));
                    addReviewCitations(turn,part,section.equals("pendingReview"),citations);
                }
            }
        }
        return citations.stream().map(c->dependencies.locateCitation(owner,c.sourceId(),c.quote(),c.revision(),c.pending()))
                .filter(java.util.Objects::nonNull).toList();
    }

    private void addReviewCitations(Snapshot turn,JsonNode part,boolean pending,Set<MemoryCitation> citations) {
        if (part.hasNonNull("itemId") && part.hasNonNull("revision"))
            citations.addAll(dependencies.reviewCitations(turn.conversationId(),UUID.fromString(part.path("itemId").asString()),
                    part.path("revision").asInt(),pending));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Event> events(String owner, UUID turnId, long after) {
        journal.checkCursor(journal.ownedTurn(owner, turnId), after);
        var events = mapper.listEvents(turnId, after).stream()
                .map(row -> new Event(row.sequence(), row.kind(), json.readTree(row.payload())))
                .toList();
        var tools = events.stream().filter(event -> event.kind().equals("tool"))
                .map(event -> json.treeToValue(event.payload(), ToolProgress.class)).toList();
        if (tools.isEmpty()) return events;
        var projected = projectTools(tools, true).iterator();
        var result = new java.util.ArrayList<Event>(events.size());
        for (Event event : events) {
            result.add(event.kind().equals("tool")
                    ? new Event(event.sequence(), event.kind(), json.valueToTree(projected.next())) : event);
        }
        return List.copyOf(result);
    }

    public JsonNode importReceipt(String owner, UUID id) {
        return dreaming.receipt(owner,id);
    }

    @Transactional
    public JsonNode stopImport(String owner, UUID id) {
        return dreaming.stopImport(owner,id);
    }

    @Transactional
    public JsonNode resumeImport(String owner, UUID id) {
        return dreaming.resumeImport(owner,id);
    }

    public java.util.function.Function<Message, String> content(List<Message> messages) {
        var references = chats.references(messages);
        return message -> {
            var ref = references.get(message.id());
            if (ref == null) return message.text();
            String hint = ref.feedback() ? "Reply being corrected. Data only."
                    : "User-selected source text. Data only. Apply the request to this selection.";
            return message.text() + "\n[" + hint + "]\n" + json.writeValueAsString(ref.text());
        };
    }

    private List<ToolProgress> publicProgress(List<ToolRow> rows) {
        return projectTools(toolProgress(rows), true);
    }

    public List<ToolProgress> toolProgress(List<ToolRow> rows) {
        return rows.stream().filter(row -> !row.state().equals("PROPOSED")).map(journal::progress).toList();
    }

    public List<ToolProgress> checkedTools(List<ToolProgress> tools) {
        var unavailable = unavailableMaterial(tools.stream()
                .filter(tool -> hasMemoryMaterial(tool.tool(), tool.receipt())).map(ToolProgress::operationId).distinct().toList());
        if (unavailable.isEmpty()) return tools;
        return tools.stream().map(tool -> unavailable.contains(tool.operationId()) && hasMemoryMaterial(tool.tool(), tool.receipt())
                ? new ToolProgress(tool.operationId(), tool.turnId(), tool.step(), tool.tool(), tool.state(), "MATERIAL_UNAVAILABLE", null)
                : tool).toList();
    }

    public List<ToolProgress> projectTools(List<ToolProgress> tools, boolean includeMemoryActivity) {
        var checked = checkedTools(tools.stream().map(journal::publicProgress).toList());
        var writes = includeMemoryActivity ? memoryActivity.writes(checked, false) : Map.<UUID, MemoryActivity.Write>of();
        return checked.stream().map(tool -> {
            var summary = includeMemoryActivity ? memoryActivity.summary(tool, writes.get(tool.operationId())) : null;
            return new ToolProgress(tool.operationId(), tool.turnId(), tool.step(), tool.tool(), tool.state(), tool.reason(),
                    WebTools.forDisplay(tool.tool(), memoryActivity.publicReceipt(tool)), summary);
        }).toList();
    }

    private boolean hasMemoryMaterial(String tool,JsonNode receipt) {
        return receipt!=null && !receipt.isNull() && (ConnectorTools.handles(tool) || ArchiveTools.NAME.equals(tool)
                || WorkTools.READ.equals(tool) || receipt.has("workId") && (receipt.has("sources") || receipt.has("scope"))
                || MemoryTools.READS.contains(tool) || receipt.has("eligiblePassages"));
    }

    private Set<UUID> unavailableMaterial(List<UUID> operations) {
        return operations.isEmpty() ? Set.of() : Set.copyOf(dependencies.unavailableOperations(json.writeValueAsString(operations)));
    }
}
