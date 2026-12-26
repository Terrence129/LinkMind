package com.linkmind.conversation.session;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.finance.input.PrivateInputs;
import com.linkmind.conversation.ConversationMapper.ExistingMessage;
import com.linkmind.conversation.ConversationMapper.QueueItem;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.memory.ConversationMemoryMapper;
import com.linkmind.conversation.session.Session.Delivery;
import com.linkmind.conversation.session.Session.ForkReceipt;
import com.linkmind.conversation.session.Session.ForkRequest;
import com.linkmind.conversation.session.Session.Input;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session.QueueAction;
import com.linkmind.conversation.session.Session.QueueChange;
import com.linkmind.conversation.session.Session.Quote;
import com.linkmind.conversation.session.Session.Receipt;
import com.linkmind.conversation.session.Session.SearchCursor;
import com.linkmind.conversation.session.Session.SearchPage;
import com.linkmind.conversation.session.Session.Submission;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.WebSearch;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import com.linkmind.conversation.work.WorkReferences;
import com.linkmind.conversation.work.WorkTriggerMapper;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelCatalog;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.linkmind.conversation.session.Session.digest;
import static com.linkmind.conversation.turn.TurnJournal.notFound;

@Service
public class SessionService {
    private final com.linkmind.media.MediaMapper media;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final ModelCatalog models;
    private final RuntimeSettings runtime;
    private final WorkAccess works;
    private final WorkReferences workReferences;
    private final WorkTriggerMapper triggers;
    private final com.linkmind.connector.ConnectorMapper connectors;
    private final OriginMapper origins;
    private final PrivateInputs privateInputs;
    private final ResultBindings results;
    private final ChatHistoryMapper chats;
    private final ConversationMemoryMapper dependencies;
    private final AudienceDraft drafts;
    private final TurnJournal journal;
    private final com.linkmind.voice.VoiceService voices;
    private final List<AgentTool.History> reusable;

    SessionService(com.linkmind.media.MediaMapper media, ConversationMapper mapper, ObjectMapper json, ModelCatalog models,
                   RuntimeSettings runtime, WorkAccess works, OriginMapper origins, ChatHistoryMapper chats,
                   ConversationMemoryMapper dependencies, AudienceDraft drafts,
                   TurnJournal journal, List<AgentTool.History> reusable, com.linkmind.voice.VoiceService voices,
                   PrivateInputs privateInputs, ResultBindings results, com.linkmind.connector.ConnectorMapper connectors, WorkReferences workReferences,
                   WorkTriggerMapper triggers) {
        this.triggers=triggers;
        this.workReferences=workReferences;
        this.connectors=connectors;
        this.privateInputs=privateInputs;
        this.results=results;
        this.media=media;
        this.voices = voices;
        this.mapper = mapper;
        this.json = json;
        this.models = models;
        this.runtime = runtime;
        this.works = works;
        this.origins = origins;
        this.chats = chats;
        this.dependencies = dependencies;
        this.drafts = drafts;
        this.journal = journal;
        this.reusable = reusable;
    }

    public List<Session> list(String owner) {
        return mapper.listConversations(owner);
    }

    public Session create(String owner) {
        return mapper.insertChat(owner, UUID.randomUUID());
    }

    @Transactional
    public Session main(String owner) {
        origins.ensureMain(owner);
        return mapper.findMain(owner);
    }

    private void requireEnabled(String owner) {
        if (!origins.enabled(owner))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "助手已暂停或删除，请在设置中恢复，或新建对话");
    }

    /**
     * Records a user message and its event in one transaction for background processing.
     * An exact retry within the same conversation returns the original receipt.
     */
    @Transactional
    public Receipt submit(String owner, UUID id, Submission input) {
        if (input.delivery() == Delivery.STEER) origins.lock(owner);
        // Verify ownership and hold the conversation lock through deduplication and turn selection.
        Session conversation = journal.ownedConversation(owner, id, true);
        validateMessage(input.text());
        if (input.clientMessageId() == null || input.provider() == null || input.model() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择模型");
        }
        Delivery mode = input.delivery();
        boolean targeted = mode == Delivery.STEER || mode == Delivery.INTERRUPT_AND_SEND;
        if (targeted != (input.targetTurnId() != null)
                || (mode == Delivery.INTERRUPT_AND_SEND) != (input.renderedThrough() != null)
                || (input.renderedThrough() != null && input.renderedThrough() < 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "发送方式与目标轮次或显示位置不匹配");
        }
        Choice choice = new Choice(input.provider(), input.model());
        var files=input.attachments()==null?List.<UUID>of():input.attachments();
        if (files.size()>6 || files.stream().anyMatch(Objects::isNull) || (!files.isEmpty() && mode==Delivery.STEER))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"最多 6 个附件，带附件请排队发送");
        boolean local=input.privateInputRefs()!=null && !input.privateInputRefs().isEmpty();
        boolean bound=local || input.resultSelection()!=null || input.workReference()!=null;
        if (bound && mode==Delivery.STEER || local && (!files.isEmpty() || input.draftSelection()!=null
                || input.requiredToolResult()!=null || input.quote()!=null || input.voiceClip()!=null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"本机材料、结果或任务引用请单独排队发送");
        String fingerprint = !bound && files.isEmpty() && mode == null && input.reasoningEffort() == null && input.draftSelection() == null
                && input.voiceClip() == null && input.webSearch() == null ? null : digest(json.writeValueAsString(input));

        // Use the original submitted payload for explicit deliveries even after queue edits.
        Optional<ExistingMessage> existing = mapper.findSubmittedMessage(id, input.clientMessageId());
        if (existing.isPresent()) {
            ExistingMessage original = existing.get();
            boolean same = fingerprint != null || original.deliveryFingerprint() != null
                    ? Objects.equals(original.deliveryFingerprint(), fingerprint)
                    : original.text().equals(input.text()) && original.provider().equals(choice.provider())
                        && original.model().equals(choice.model())
                        && Objects.equals(original.requiredToolResult(), input.requiredToolResult())
                        && Objects.equals(chats.reference(original.messageId()), input.quote());
            if (!same) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此发送标识已用于不同的消息");
            }
            return new Receipt(original.messageId(), original.turnId());
        }

        if ("MAIN".equals(conversation.entry())) requireEnabled(owner);
        Snapshot target = targeted ? journal.ownedTurn(owner, input.targetTurnId()) : null;
        if (target != null && !target.conversationId().equals(id)) throw notFound();
        if (target != null && target.state().equals("QUEUED")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "目标轮次还在排队");
        }
        boolean steer = mode == Delivery.STEER && target.state().equals("RUNNING");
        if (steer && (!target.provider().equals(choice.provider()) || !target.model().equals(choice.model()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当轮改向请使用正在运行的模型");
        }

        if (mode == Delivery.STEER) requireWebTarget(owner, target.id());
        if (steer && input.reasoningEffort() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "当轮改向沿用运行中的思考强度");
        }
        WebSearch webSearch = Objects.requireNonNullElse(input.webSearch(), WebSearch.AUTO);
        if (steer && input.webSearch() != null && input.webSearch() != target.webSearch()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当轮改向沿用当前联网设置，切换后请排队或打断发送");
        }
        Settings route = steer ? null : models.settings(choice, input.reasoningEffort());
        if (input.requiredToolResult() != null && !mapper.ownsToolResult(id, input.requiredToolResult())) {
            throw notFound();
        }
        String quoteText = input.quote() == null ? null : selectedText(id, input.quote());
        if (mode == Delivery.INTERRUPT_AND_SEND) journal.cancelLocked(target, input.renderedThrough());
        Optional<Snapshot> destination = steer ? Optional.of(target) : Optional.empty();
        if (mode == null && files.isEmpty() && !bound) {
            destination = mapper.findPendingTail(id)
                    .filter(turn -> turn.provider().equals(choice.provider()) && turn.model().equals(choice.model())
                            && Objects.equals(turn.reasoningEffort(), input.reasoningEffort())
                            && turn.webSearch() == webSearch && webSearch != WebSearch.SEARCH);
        }
        var submitted = new Input(id, conversation.entry(), owner, choice, input.text(), input.clientMessageId());
        Message message = append(submitted, destination, webSearch, () -> route);
        if (chats.submitted(owner,message.id())!=1) throw notFound();
        privateInputs.bind(owner,id,message.id(),input.privateInputRefs());
        if (input.resultSelection()!=null) results.select(owner,id,message.id(),input.resultSelection());
        if (input.workReference()!=null) workReferences.bind(owner,id,message.id(),input.workReference());
        for (int i=0;i<files.size();i++) {
            if (media.bind(files.get(i),id,message.id(),i)!=1) throw new ResponseStatusException(HttpStatus.CONFLICT,"附件不可用，请重新上传");
        }
        if (input.voiceClip() != null) voices.attach(owner,id,message.id(),input.voiceClip(),input.text());
        UUID turnId = message.turnId();
        long sequence = message.sequence();
        if ((mode != null && !steer) || bound) mapper.setDeferred(turnId);
        if (input.draftSelection() != null) drafts.bind(owner, message.id(), input.text(), input.draftSelection());
        if (fingerprint != null) mapper.recordDelivery(message.id(), fingerprint);
        if (steer) mapper.markSteer(turnId, sequence);
        if (input.requiredToolResult() != null) {
            mapper.requireToolResult(message.id(), input.requiredToolResult());
        }
        if (quoteText != null) {
            chats.quote(message.id(), input.quote(), quoteText);
            dependencies.markQuote(message.id(), input.quote().messageId());
            dependencies.copyMaterial(message.id(), input.quote().messageId());
            dependencies.recordBackground(message.id(), json.writeValueAsString(List.of(input.quote().messageId())), "[]");
        }
        if (sequence == 1 && conversation.entry().equals("CHAT")) {
            int end = input.text().offsetByCodePoints(0, Math.min(32, input.text().codePointCount(0, input.text().length())));
            mapper.updateTitle(id, local || input.resultSelection()!=null ? "本机资料与结果" : input.text().substring(0, end).strip());
        }
        return new Receipt(message.id(), turnId);
    }

    public Receipt deliver(Input input, String effort, WebSearch webSearch) {
        var message = append(input, Optional.empty(), webSearch, () -> models.settings(input.choice(), effort));
        return new Receipt(message.id(), message.turnId());
    }

    public Receipt deliver(Input input, Optional<Snapshot> destination) {
        WebSearch search = "WORKER".equals(input.entry()) && destination.isEmpty() && triggers.publicWeb(input.sessionId())
                ? WebSearch.AUTO : null;
        var message = append(input, destination, search, () -> models.settings(input.choice(),
                works.worker(input.sessionId()).map(WorkAccess.Item::reasoningEffort).orElse(null)));
        return new Receipt(message.id(), message.turnId());
    }

    /** All callers already hold the target session lock. The message and SSE event commit together. */
    private Message append(Input input, Optional<Snapshot> destination, WebSearch webSearch, Supplier<Settings> route) {
        UUID id = input.sessionId();
        long sequence = mapper.nextMessageSequence(id);
        Choice choice = input.choice();
        UUID turn = destination.filter(t -> t.provider().equals(choice.provider()) && t.model().equals(choice.model()))
                .map(Snapshot::id).orElseGet(() -> journal.createTurn(id, input.entry(), sequence, choice,
                        runtime.snapshot(input.owner(), choice, route.get()), webSearch));
        var message = mapper.insertMessage(UUID.randomUUID(), id, turn, sequence, "user", input.operation(), input.text());
        journal.appendEvent(turn, "message", message);
        return message;
    }

    @Transactional
    public UUID changeQueue(String owner, UUID conversationId, UUID messageId, QueueChange change) {
        if (change.action() == QueueAction.STEER || change.action() == QueueAction.EDIT) origins.lock(owner);
        if ("MAIN".equals(journal.ownedConversation(owner, conversationId, true).entry())) requireEnabled(owner);
        Message moved = changeQueueLocked(owner, conversationId, messageId, change);
        return moved == null ? null : moved.turnId();
    }

    private void requireWebTarget(String owner, UUID turn) {
        if (!origins.canContinue(owner, turn))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前轮次的来源或授权不支持此操作，请单独排队发送");
    }

    public Message changeQueueLocked(String owner, UUID conversationId, UUID messageId, QueueChange change) {
        if (change.action() == null || change.version() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少队列操作或版本");
        }
        List<QueueItem> queue = mapper.listQueue(List.of(conversationId));
        QueueItem item = queue.stream().filter(entry -> entry.messageId().equals(messageId)
                && entry.version() == change.version()).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "队列已更新，请刷新后再操作"));
        if (change.action()==QueueAction.EDIT || change.action()==QueueAction.STEER)
            requireWebTarget(owner, item.turnId());
        switch (change.action()) {
            case EDIT -> {
                validateMessage(change.text());
                mapper.editQueuedMessage(messageId, change.text());
                // Only an existing Web admission can follow an edit. No bindings are copied
                // from a previous login, a worker input or a legacy queue item.
                if (!item.text().equals(change.text()) && chats.edited(messageId)==1)
                    privateInputs.bind(owner,conversationId,messageId,List.of());
                mapper.updateQueuePosition(item.turnId(), item.position());
            }
            case REMOVE -> journal.endTurn(item.turnId(), "CANCELLED", "QUEUE_WITHDRAWN");
            case STEER -> {
                if (media.list(conversationId).stream().anyMatch(f->messageId.equals(f.messageId())))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"带附件的消息请保留排队发送");
                Snapshot running = mapper.findRunning(conversationId)
                        .filter(turn -> turn.id().equals(change.targetTurnId()))
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "运行轮次已更新，请刷新后再操作"));
                requireWebTarget(owner, running.id());
                var queued = mapper.findScopedTurn(conversationId, item.turnId()).orElseThrow();
                if (queued.webSearch() != running.webSearch()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "联网设置不同，请保留排队发送");
                }
                long sequence = mapper.nextMessageSequence(conversationId);
                Message moved = mapper.moveQueuedMessage(messageId, running.id(), sequence);
                journal.endTurn(item.turnId(), "CANCELLED", "QUEUE_WITHDRAWN");
                mapper.markSteer(running.id(), sequence);
                journal.appendEvent(running.id(), "message", moved);
                return moved;
            }
            case UP, DOWN -> {
                int index = queue.indexOf(item) + (change.action() == QueueAction.UP ? -1 : 1);
                if (index < 0 || index >= queue.size() || !queue.get(index).messageId().equals(change.neighborId())) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "队列顺序已更新");
                }
                QueueItem neighbor = queue.get(index);
                mapper.updateQueuePosition(item.turnId(), neighbor.position());
                mapper.updateQueuePosition(neighbor.turnId(), item.position());
            }
        }
        return null;
    }

    private static void validateMessage(String text) {
        if (text == null || text.isBlank() || text.length() > 20_000 || text.indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效消息");
        }
    }

    @Transactional
    public ForkReceipt fork(String owner, UUID parent, ForkRequest input) {
        var original = journal.ownedConversation(owner, parent, true);
        if (!original.entry().equals("CHAT") || input.operationId() == null || input.messageId() == null
                || input.provider() == null || input.model() == null
                || (input.text() != null && !Session.validText(input.text(), 20_000))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分支参数无效");
        }
        String fingerprint = digest(json.writeValueAsString(input));
        var prior = chats.forkByOperation(parent, input.operationId());
        if (prior.isPresent()) {
            if (!prior.get().fingerprint().equals(fingerprint)) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话内容已变化，请重新读取");
            journal.ownedConversation(owner, prior.get().childId(), false);
            UUID turn = mapper.listTurns(prior.get().childId()).get(1).id();
            return new ForkReceipt(prior.get().childId(), turn);
        }
        Message anchor = chats.stableMessage(parent, input.messageId()).orElseThrow(TurnJournal::notFound);
        boolean edit = input.text() != null;
        if (edit != anchor.role().equals("user") || !anchor.revision().equals(input.revision())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "原消息已变化，请重新打开对话");
        }
        var decision = edit ? Optional.<ChatHistoryMapper.Decision>empty() : chats.decision(anchor.id());
        if (!edit && decision.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话内容已变化，请重新读取");
        long cutoff = decision.map(ChatHistoryMapper.Decision::cutoff)
                .orElseGet(() -> Math.max(anchor.sequence() - 1, mapper.deferredExecutionSequence(anchor.turnId())));
        var ids = new HashSet<UUID>();
        decision.ifPresent(call -> {
            ids.addAll(journal.identifiers(call.messageIds()));
            ids.addAll(journal.identifiers(call.sourceIds()));
        });
        var inherited = mapper.listModelContext(parent, anchor.turnId(), cutoff).stream()
                .filter(message -> !message.text().isEmpty() && !message.id().equals(anchor.id()))
                .filter(message -> edit || ids.contains(message.id())).toList();
        if (!edit && inherited.stream().noneMatch(m -> m.role().equals("user"))) throw new ResponseStatusException(HttpStatus.CONFLICT, "对话内容已变化，请重新读取");

        Choice choice = new Choice(input.provider(), input.model());
        Settings settings = runtime.snapshot(owner, choice, models.settings(choice, input.reasoningEffort()));
        Session child = mapper.insertChat(owner, UUID.randomUUID());
        chats.saveFork(child.id(), parent, anchor.id(), cutoff, input.operationId(), fingerprint);
        chats.inheritGuards(child.id(), parent);
        chats.inheritToolAccess(child.id(), parent);
        UUID seed = journal.createTurn(child.id(), child.entry(), mapper.nextMessageSequence(child.id()), choice, settings);
        var copied = new java.util.HashMap<UUID, Message>();
        var references = chats.references(inherited);
        for (Message message : inherited) {
            long sequence = mapper.nextMessageSequence(child.id());
            var copy = mapper.insertMessage(UUID.randomUUID(), child.id(), seed, sequence, message.role(),
                    message.role().equals("user") ? UUID.randomUUID() : null, message.text());
            dependencies.markFork(copy.id(), message.id());
            if (message.role().equals("user")) media.copy(message.id(),child.id(),copy.id());
            dependencies.copyMaterial(copy.id(), message.id());
            dependencies.recordBackground(copy.id(), json.writeValueAsString(List.of(message.id())), "[]");
            copied.put(message.id(), copy);
            var quote = references.get(message.id());
            Message source = quote == null ? null : copied.get(quote.sourceId());
            if (source != null) chats.quote(copy.id(), quote.reference(source.id(), source.revision()), quote.text());
        }
        journal.endTurn(seed, "COMPLETED", "FORK_SEED");
        var permittedFacts = new java.util.ArrayList<>(chats.inheritedFacts(parent));
        permittedFacts.addAll(mapper.listTools(List.of(parent)));
        Set<UUID> exact = decision.map(call -> journal.identifiers(call.toolIds())).orElse(Set.of());
        Set<UUID> prefixTurns = inherited.stream().map(Message::turnId).collect(java.util.stream.Collectors.toSet());
        var access = mapper.toolAccess(parent);
        for (ToolRow fact : permittedFacts) {
            if (access.allowed() && fact.accessVersion() == access.version()
                    && reusable.stream().anyMatch(r -> r.inheritable(owner, fact.tool()))
                    && Set.of("SUCCEEDED", "UNKNOWN").contains(fact.state())
                    && (edit ? prefixTurns.contains(fact.turnId()) && !fact.turnId().equals(anchor.turnId())
                    : exact.contains(fact.operationId()))) chats.saveFact(child.id(), fact.operationId());
        }
        long sequence = mapper.nextMessageSequence(child.id());
        UUID turn = journal.createTurn(child.id(), child.entry(), sequence, choice, settings,
                Objects.requireNonNullElse(input.webSearch(), WebSearch.AUTO));
        // 编辑问题需要新用户消息；重新生成回答时，刚复制的历史已含当时的问题。
        if (edit) {
            var revised = mapper.insertMessage(UUID.randomUUID(), child.id(), turn, sequence, "user", input.operationId(), input.text());
            if (chats.submitted(owner,revised.id())!=1) throw notFound();
            media.copy(anchor.id(),child.id(),revised.id());
            journal.appendEvent(turn, "message", revised);
        }
        mapper.updateTitle(child.id(), original.title() + (edit ? " · 修改" : " · 重新生成"));
        return new ForkReceipt(child.id(), turn);
    }

    public SearchPage search(String owner, String term, OffsetDateTime before, UUID beforeId) {
        if (term == null || term.isBlank()) return new SearchPage(List.of(), null);
        if (!Session.validText(term, 160) || (before == null) != (beforeId == null)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "搜索参数无效");
        var results = chats.search(owner, term.strip(), before, beforeId, 21);
        var page = results.stream().limit(20).toList();
        var last = results.size() > 20 ? page.getLast() : null;
        return new SearchPage(page, last == null ? null : new SearchCursor(last.hitAt(), last.conversationId()));
    }

    @Transactional
    public void changeHistory(String owner, UUID id, String action) {
        if ("delete".equals(action)) {
            origins.lock(owner);
            origins.lockMain(owner);
        }
        var conversation = journal.ownedConversation(owner, id, true);
        switch (action) {
            case "archive" -> chats.archive(id, true);
            case "unarchive" -> chats.archive(id, false);
            case "delete" -> {
                if (!conversation.entry().equals("CHAT"))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"请在助手设置中确认删除和共享记忆的清理范围");
                for (UUID worker:works.lockWorkers(owner,id)) cancelDeleted(worker);
                works.retire(owner,id);
                cancelDeleted(id);
                chats.delete(id);
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "会话操作无效");
        }
    }

    private void cancelDeleted(UUID id) {
        connectors.stopForWork(id);
        for (UUID turn : works.liveTurns(id))
            journal.cancelLocked(mapper.findScopedTurn(id,turn).orElseThrow(),null,"CONVERSATION_DELETED");
    }

    private String selectedText(UUID conversation, Quote quote) {
        var message = chats.stableMessage(conversation, quote.messageId()).orElseThrow(TurnJournal::notFound);
        String text = message.text();
        if (!message.revision().equals(quote.revision())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "引用原文已变化，请重新选取");
        }
        if (Boolean.TRUE.equals(quote.feedback()) && (!"assistant".equals(message.role()) || quote.start() != 0 || quote.end() != text.length()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "只能纠正完整的助手回复");
        if (quote.start() < 0 || quote.end() > text.length() || quote.start() >= quote.end()
                || quote.end() - quote.start() > 8000 || splitsCharacter(text, quote.start())
                || splitsCharacter(text, quote.end())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效的引用选区");
        return text.substring(quote.start(), quote.end());
    }

    private static boolean splitsCharacter(String text, int offset) {
        return offset > 0 && offset < text.length() && Character.isLowSurrogate(text.charAt(offset))
                && Character.isHighSurrogate(text.charAt(offset - 1));
    }
}
