package com.linkmind.conversation;

import com.linkmind.action.RoomTools.Outcome;
import com.linkmind.channel.WechatMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static com.linkmind.conversation.ConversationStore.*;

@Service
public class WorkService {
    private final ConversationStore store;
    private final WorkMapper works;
    private final WorkTools workTools;
    private final ConversationMapper mapper;
    private final WechatMapper wechat;
    private final NoticeMapper notices;
    private final RuntimeSettings runtime;
    private final ModelCatalog models;
    private final ObjectMapper json;

    WorkService(ConversationStore store, WorkMapper works, WorkTools workTools,
            ConversationMapper mapper, WechatMapper wechat, NoticeMapper notices,
            RuntimeSettings runtime, ModelCatalog models, ObjectMapper json) {
        this.store = store;
        this.works = works;
        this.workTools = workTools;
        this.mapper = mapper;
        this.wechat = wechat;
        this.notices = notices;
        this.runtime = runtime;
        this.models = models;
        this.json = json;
    }

    @Transactional
    public WorkView changeWorkQueue(String owner, UUID workId, UUID messageId, QueueChange change) {
        var item = store.ownWork(owner, workId);
        if (item.closed()) throw workConflict();
        Message moved = store.changeQueueLocked(item.workerId(), messageId, change);
        if (moved != null) works.retargetInput(workId, moved.id(), moved.turnId(), moved.text());
        works.touch(workId);
        return store.workView(works.find(workId).orElseThrow());
    }

    @Transactional
    public WorkView setWorkReasoning(String owner, UUID workId, long version, String effort) {
        var item = store.ownWork(owner, workId);
        if (item.closed() || item.version() != version) throw workConflict();
        models.settings(new Choice(item.provider(), item.model()), effort);
        works.setReasoningEffort(workId, effort);
        return store.workView(works.find(workId).orElseThrow());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<WorkView> workItems(String owner, UUID conversationId, boolean openOnly) {
        return store.ownedConversation(owner, conversationId, false).entry().equals("MAIN")
                ? (openOnly ? works.open(conversationId) : works.list(conversationId)).stream()
                    .filter(store::validGrant).map(store::workView).toList()
                : List.of();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WorkView viewWork(String owner, UUID id) {
        var item = works.find(id).orElseThrow(ConversationStore::notFound);
        store.ownedConversation(owner, item.mainId(), false);
        if (!store.validGrant(item)) throw notFound();
        return store.workView(item);
    }

    @Transactional
    public ToolProgress executeWorkTool(Work work, Step step, String callId, JsonNode args, Supplier<String> stop) {
        store.lockToolScope(work);
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        String name = row.tool();
        String reason = store.toolDenial(work, step, row, stop.get(), !workTools.readOnly(name));
        if (reason == null && workTools.find(works.entry(work.conversationId()), name)
                .filter(t -> step.definitions().contains(t.definition())).isEmpty()) reason = "TOOL_NOT_DECLARED";
        if (reason == null && !workTools.valid(name, args)) reason = "TOOL_ARGUMENTS";
        if (!"PROPOSED".equals(row.state())) return reason == null ? store.progress(row) : redacted(row, reason);
        if (reason != null) return store.settle(row, new Outcome("SKIPPED", reason, null));
        var worker = works.worker(work.conversationId());
        var origin = worker.isEmpty() ? works.origin(work.turnId(), step.number()) : Optional.<UUID>empty();
        return switch (name) {
            case WorkTools.ACCEPT -> origin.map(id -> acceptWork(work, row, args, id, row.accessVersion()))
                    .orElseGet(() -> store.settle(row, new Outcome("SKIPPED", "WORK_ORIGIN_REQUIRED", null)));
            case WorkTools.MANAGE -> manageWork(work, row, args, origin.orElse(null));
            case WorkTools.READ -> works.find(WorkTools.id(args))
                    .filter(item -> item.mainId().equals(work.conversationId()) && store.validGrant(item))
                    .map(item -> store.settle(row, new Outcome("SUCCEEDED", null, json.valueToTree(store.workView(item, true)))))
                    .orElseGet(() -> store.settle(row, new Outcome("SKIPPED", "WORK_NOT_VISIBLE", null)));
            case WorkTools.SCHEDULE, WorkTools.WAIT, WorkTools.REPORT, WorkTools.UPDATE, WorkTools.HAND_BACK -> reportWork(work, worker.orElseThrow(), row, args);
            default -> throw new IllegalStateException("Unexpected work tool");
        };
    }

    private ToolProgress acceptWork(Work main, ToolRow row, JsonNode args, UUID origin, long grant) {
        UUID id = UUID.randomUUID();
        String title = args.path("title").asString();
        String goal = args.path("goal").asString();
        Conversation conversation = works.createWorker(UUID.randomUUID(), main.conversationId(), title);
        Receipt receipt = store.workerMessage(conversation.id(), "WORKER", main.owner(), main.choice(),
                "Accepted assignment. Goal and limits:\n" + goal, id, false);
        works.create(id, main.conversationId(), conversation.id(), row.operationId(), origin, title, goal, grant, receipt.turnId());
        return store.settle(row, workOutcome(works.worker(conversation.id()).orElseThrow()));
    }

    private ToolProgress manageWork(Work main, ToolRow row, JsonNode args, UUID origin) {
        var visible = works.find(WorkTools.id(args)).filter(item -> item.mainId().equals(main.conversationId()) && store.validGrant(item));
        if (origin == null || visible.isEmpty()) return store.settle(row, new Outcome("SKIPPED", "WORK_NOT_VISIBLE", null));
        store.lock(visible.get().workerId());
        var item = works.find(visible.get().id()).orElseThrow();
        String action = args.path("action").asString();
        if (action.equals("withdraw")) {
            if (item.version() != args.path("version").asLong() || item.closed()) {
                return store.settle(row, new Outcome("SKIPPED", "WORK_VERSION_CHANGED", null));
            }
            withdraw(item);
        } else {
            if (works.returnedBy(origin, item.id())) {
                return store.settle(row, new Outcome("SKIPPED", "WORK_INPUT_CONFLICT", null));
            }
            WorkAction command = action.equals("reply") ? WorkAction.STEER : WorkAction.valueOf(action.toUpperCase(java.util.Locale.ROOT));
            String text = args.path("text").asString();
            if ((command == WorkAction.PAUSE || command == WorkAction.RESUME) && text.isBlank()) text = null;
            try {
                controlWorkLocked(main.owner(), item,
                        new WorkCommand(origin, args.path("version").asLong(), command, text, null), false);
            } catch (WorkRejection rejected) {
                return store.settle(row, new Outcome("SKIPPED", "WORK_STATE_CHANGED", json.createObjectNode()
                        .put("version", item.version()).put("state", item.state()).put("message", rejected.getReason())));
            }
        }
        return store.settle(row, workOutcome(works.find(item.id()).orElseThrow()));
    }

    private ToolProgress reportWork(Work worker, WorkMapper.Item item, ToolRow row, JsonNode args) {
        String question = args.path("question").asString(null);
        String eventKey = args.path("eventKey").asString(null);
        String report = args.path("text").asString(null);
        long version = item.version() + 1;
        switch (row.tool()) {
            case WorkTools.SCHEDULE -> {
                OffsetDateTime due;
                try { due = OffsetDateTime.parse(args.path("at").asString()); }
                catch (java.time.DateTimeException invalid) {
                    return store.settle(row,new Outcome("SKIPPED","INVALID_WAKE_TIME",null));
                }
                if (works.schedule(row.operationId(),item.id(),due,args.path("reason").asString())!=1)
                    return store.settle(row,new Outcome("SKIPPED","INVALID_OR_PENDING_WAKE",null));
                works.transition(item.id(),"WAITING",null,null,worker.turnId());
            }
            case WorkTools.WAIT -> {
                works.transition(item.id(), "WAITING", question, eventKey, worker.turnId());
                if (question != null) {
                    works.publish(row.operationId(), item.id(), version, "QUESTION", question);
                    wechat.queueWorkNotice(row.operationId(), worker.turnId());
                }
            }
            case WorkTools.REPORT, WorkTools.UPDATE -> {
                boolean more = works.liveTurns(item.workerId()).stream().anyMatch(id -> !id.equals(worker.turnId()));
                boolean updating = row.tool().equals(WorkTools.UPDATE);
                String state = more ? "ACTIVE" : updating ? "WAITING" : "COMPLETED";
                works.transition(item.id(), state, null, state.equals("COMPLETED") ? null : item.eventKey(), worker.turnId());
                if (state.equals("COMPLETED")) {
                    works.clearAlarm(item.id());
                    notices.stopWork(item.id());
                    wechat.invalidateWatchedReplies(item.id());
                }
                works.publish(row.operationId(), item.id(), version, "RESULT", report);
                wechat.queueWorkNotice(row.operationId(), worker.turnId());
            }
            case WorkTools.HAND_BACK -> {
                var human = works.latestHuman(item.id(), worker.turnId());
                if (human.isEmpty()) return store.settle(row, new Outcome("SKIPPED", "WORK_ORIGIN_REQUIRED", null));
                store.workerMessage(item.mainId(), "MAIN", worker.owner(), worker.choice(), human.get().text(),
                        row.operationId(), true);
                works.transition(item.id(), "WAITING", null, item.eventKey(), worker.turnId());
                works.publish(row.operationId(), item.id(), version, "HAND_BACK", report);
                wechat.queueWorkNotice(row.operationId(), worker.turnId());
            }
            default -> throw new IllegalStateException("Unexpected worker report");
        }
        var progress = store.settle(row, workOutcome(works.find(item.id()).orElseThrow()));
        store.skipUnstarted(worker.turnId(), "WORK_REPORTED");
        store.endTurn(worker.turnId(), "COMPLETED", "WORK_REPORTED");
        if ((row.tool().equals(WorkTools.UPDATE) || row.tool().equals(WorkTools.SCHEDULE) || (row.tool().equals(WorkTools.WAIT) && question == null))
                && !works.pending(item.id()).isEmpty()) {
            store.drain(works.find(item.id()).orElseThrow(), worker.owner());
        }
        return progress;
    }

    @Transactional
    public WorkView replyWork(String owner, UUID id, WorkReply reply) {
        var item = store.ownWork(owner, id);
        if (reply.operationId() == null || !WorkTools.text(reply.text(), 6000)) throw workError("请输入有效答复");
        String sourceId = reply.operationId().toString();
        var prior = works.input(id, "human", sourceId);
        if (prior.isPresent()) {
            if (!prior.get().text().equals(reply.text())) throw workConflict();
            return store.workView(item);
        }
        if (reply.version() != item.version() || item.closed() || item.question() == null) throw workConflict();
        if (item.state().equals("PAUSED")) throw workConflict();
        store.receive(item, owner, "human", sourceId, reply.text(), true);
        return store.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView withdrawWork(String owner, UUID id, long version) {
        var item = store.ownWork(owner, id);
        if (item.state().equals("WITHDRAWN")) return store.workView(item);
        if (version != item.version() || item.closed()) throw workConflict();
        withdraw(item);
        return store.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView workEvent(String owner, UUID id, WorkEvent event) {
        var item = store.ownWork(owner, id);
        if (!WorkTools.text(event.eventId(), 128) || !WorkTools.text(event.text(), 6000)
                || !WorkTools.text(event.eventKey(), 120)) throw workError("事件参数无效");
        var prior = works.input(id, "fixture:" + event.eventKey(), event.eventId());
        if (prior.isPresent()) {
            if (!prior.get().text().equals(event.text())) throw workConflict();
            return store.workView(item);
        }
        if (item.closed() || !event.eventKey().equals(item.eventKey())) throw workConflict();
        store.receive(item, owner, "fixture:" + event.eventKey(), event.eventId(), event.text(), item.question() == null && !item.state().equals("PAUSED"));
        return store.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView resumeWork(String owner, UUID id, long version) {
        var item = store.ownWork(owner, id);
        if (item.version() != version || !item.state().equals("ACTIVE")
                || !Set.of("FAILED", "INTERRUPTED", "COMPLETED").contains(item.turnState())) throw workConflict();
        Receipt receipt = store.workerMessage(item.workerId(), "WORKER", owner, new Choice(item.provider(), item.model()),
                "The user resumed this work. Continue with the existing facts and receipts.", UUID.randomUUID(), false);
        mapper.setRecovery(receipt.turnId(), item.lastTurnId());
        works.transition(id, "ACTIVE", null, item.eventKey(), receipt.turnId());
        return store.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView controlWork(String owner, UUID id, WorkCommand input) {
        var item = store.ownWork(owner, id);
        controlWorkLocked(owner, item, input, true);
        return store.workView(works.find(id).orElseThrow());
    }

    private void controlWorkLocked(String owner, WorkMapper.Item item, WorkCommand input, boolean fromCard) {
        if (input.operationId() == null || input.action() == null || input.version() == null) {
            throw workError("缺少事项操作、标识或版本");
        }
        boolean offersText = input.action() == WorkAction.RESUME || input.action() == WorkAction.PAUSE;
        if ((!offersText || input.text() != null) && !WorkTools.text(input.text(), 6000)) {
            throw workError("请输入有效的事项要求");
        }
        if (input.targetTurnId() != null && input.action() != WorkAction.INTERRUPT_AND_SEND) {
            throw workError("只有打断后继续需要指定正在处理的轮次");
        }
        String fingerprint = digest(json.writeValueAsString(java.util.Arrays.asList(input.action(), input.text(), input.targetTurnId())));
        var existing = works.command(item.id(), input.operationId());
        if (existing.isPresent()) {
            if (!existing.get().equals(fingerprint)) throw workConflict();
            return;
        }
        if (item.version() != input.version() || item.state().equals("WITHDRAWN")) throw workConflict();
        if (input.text()!=null && !input.text().isBlank()) works.clearAlarm(item.id());

        Snapshot running = mapper.findRunning(item.workerId()).orElse(null);
        switch (input.action()) {
            case PAUSE -> {
                if (item.state().equals("COMPLETED")) throw workConflict();
                if (!item.state().equals("PAUSED")) {
                    notices.stopWork(item.id());
                    works.pause(item.id(), running == null ? item.lastTurnId() : running.id());
                    wechat.invalidateWatchedReplies(item.id());
                    if (running != null) store.cancelLocked(running, null, "WORK_PAUSED");
                }
            }
            case RESUME -> {
                if (!item.state().equals("PAUSED")) throw workConflict();
                resumePaused(owner, item, input);
            }
            case STEER -> {
                if (item.state().equals("PAUSED")) {
                    saveHumanInput(item, input);
                    works.touch(item.id());
                } else {
                    acceptWorkInput(owner, item, input, running, null);
                    if (item.question() != null && !works.pending(item.id()).isEmpty()) {
                        store.drain(works.find(item.id()).orElseThrow(), owner);
                    }
                }
            }
            case QUEUE -> acceptWorkInput(owner, item, input, null, null);
            case INTERRUPT_AND_SEND -> {
                if (fromCard && (input.targetTurnId() == null || running == null
                        || !input.targetTurnId().equals(running.id()))) throw workConflict();
                if (item.state().equals("PAUSED")) throw workConflict();
                acceptWorkInput(owner, item, input, null, running);
            }
        }
        works.record(item.id(), input.operationId(), fingerprint);
    }

    private void saveHumanInput(WorkMapper.Item item, WorkCommand input) {
        String key = input.operationId().toString();
        if (works.register(item.id(), "human", key, input.text(), item.version()) == 0) throw workConflict();
    }

    private void acceptWorkInput(String owner, WorkMapper.Item item, WorkCommand input, Snapshot destination, Snapshot replaced) {
        saveHumanInput(item, input);
        if (replaced != null) store.cancelLocked(replaced, null, "WORK_REPLACED");
        Receipt receipt = appendWorkInput(owner, item, input.text(), input.operationId(), destination);
        if (input.action() == WorkAction.STEER && destination != null && destination.state().equals("RUNNING")) {
            mapper.markSteer(receipt.turnId(), mapper.lastMessageSequence(item.workerId()));
        }
        if (input.action() == WorkAction.QUEUE) mapper.setDeferred(receipt.turnId());
        if (replaced != null || (input.action() == WorkAction.STEER && item.state().equals("WAITING"))) {
            mapper.prioritizeTurn(item.workerId(), receipt.turnId());
        }
        works.delivered(item.id(), "human", input.operationId().toString(), receipt.turnId(), receipt.messageId());
        if (input.action() == WorkAction.QUEUE && Set.of("PAUSED", "WAITING").contains(item.state())) {
            works.touch(item.id());
        } else {
            works.transition(item.id(), "ACTIVE", null, item.eventKey(), receipt.turnId());
        }
    }

    private Receipt appendWorkInput(String owner, WorkMapper.Item item, String text, UUID operation, Snapshot destination) {
        return store.saveWorkerMessage(item.workerId(), "WORKER", owner, new Choice(item.provider(), item.model()),
                text, operation, Optional.ofNullable(destination));
    }

    private void resumePaused(String owner, WorkMapper.Item item, WorkCommand input) {
        if (input.text() != null) saveHumanInput(item, input);
        List<WorkMapper.Inbox> pending = works.pending(item.id());
        boolean instructed = pending.stream().anyMatch(message -> message.source().equals("human"));
        if ("WAITING".equals(item.pausedFrom()) && !instructed) {
            works.transition(item.id(), "WAITING", item.question(), item.eventKey(), item.lastTurnId());
            if (item.question() == null && !pending.isEmpty()) store.drain(works.find(item.id()).orElseThrow(), owner);
            return;
        }
        var stopped = mapper.findScopedTurn(item.workerId(), item.lastTurnId()).orElseThrow();
        Snapshot next = stopped.state().equals("QUEUED") ? stopped : null;
        if (next == null && !instructed && !"WORK_PAUSED".equals(stopped.reason())
                && !works.liveTurns(item.workerId()).isEmpty()) {
            works.transition(item.id(), "ACTIVE", null, item.eventKey(), item.lastTurnId());
            if (!pending.isEmpty()) store.drain(works.find(item.id()).orElseThrow(), owner);
            return;
        }
        if (next == null) {
            long sequence = mapper.nextMessageSequence(item.workerId());
            Choice choice = new Choice(item.provider(), item.model());
            UUID successor = store.createTurn(new Conversation(item.workerId(), "WORKER", item.title(), null),
                    sequence, choice, runtime.snapshot(owner, choice, models.settings(choice, item.reasoningEffort())));
            mapper.prioritizeTurn(item.workerId(), successor);
            if ("WORK_PAUSED".equals(stopped.reason())) mapper.setRecovery(successor, stopped.id());
            next = mapper.findScopedTurn(item.workerId(), successor).orElseThrow();
        }
        if (!instructed && !next.id().equals(stopped.id())) {
            appendWorkInput(owner, item, "The user resumed this work. Continue using the current goal and confirmed progress.",
                    input.operationId(), next);
        }
        for (var message : pending.stream().sorted(java.util.Comparator.comparing(value -> !value.source().equals("human"))).toList()) {
            String content = workInputText(message);
            UUID operation = message.source().equals("human") ? UUID.fromString(message.sourceId()) : UUID.randomUUID();
            Receipt receipt = appendWorkInput(owner, item, content, operation, next);
            works.delivered(item.id(), message.source(), message.sourceId(), receipt.turnId(), receipt.messageId());
        }
        works.transition(item.id(), "ACTIVE", null, item.eventKey(), next.id());
    }

    private void withdraw(WorkMapper.Item item) {
        notices.stopWork(item.id());
        works.clearAlarm(item.id());
        works.transition(item.id(), "WITHDRAWN", null, null, item.lastTurnId());
        wechat.invalidateWatchedReplies(item.id());
        for (UUID turn : works.liveTurns(item.workerId())) {
            mapper.cancelUnfinishedCalls(turn, "WORK_WITHDRAWN");
            store.skipUnstarted(turn, "WORK_WITHDRAWN");
            store.endTurn(turn, "CANCELLED", "WORK_WITHDRAWN");
        }
    }

    private Outcome workOutcome(WorkMapper.Item item) {
        return new Outcome("SUCCEEDED", null, json.createObjectNode().put("workId", item.id().toString())
                .put("version", item.version()).put("state", item.state()));
    }
}
