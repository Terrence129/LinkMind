package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.archive.ArchiveTools;
import com.linkmind.channel.archive.HistoryWork;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.ConversationMapper.ToolRow;
import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.context.InputGuard;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.session.Session.Input;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.session.Session.QueueChange;
import com.linkmind.conversation.session.Session.Receipt;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.session.SessionService;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkView.WorkAction;
import com.linkmind.conversation.work.WorkView.WorkCommand;
import com.linkmind.conversation.work.WorkView.WorkEvent;
import com.linkmind.conversation.work.WorkView.WorkRejection;
import com.linkmind.conversation.work.WorkView.WorkReply;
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

import static com.linkmind.conversation.session.Session.digest;
import static com.linkmind.conversation.turn.TurnJournal.notFound;
import static com.linkmind.conversation.turn.TurnJournal.redacted;
import static com.linkmind.conversation.work.WorkInbox.workInputText;
import static com.linkmind.conversation.work.WorkView.workConflict;
import static com.linkmind.conversation.work.WorkView.workError;

@Service
public class WorkService {
    private final TurnJournal journal;
    private final InputGuard guard;
    private final SessionService sessions;
    private final WorkInbox inbox;
    private final WorkMapper works;
    private final WorkTools workTools;
    private final ArchiveTools archives;
    private final HistoryWork history;
    private final ConversationMapper mapper;
    private final ChannelMapper channel;
    private final ConnectorMapper connectors;
    private final NoticeMapper notices;
    private final RuntimeSettings runtime;
    private final ModelCatalog models;
    private final ObjectMapper json;
    private final OriginMapper origins;
    private final WorkObservations observations;
    private final WorkTriggers triggers;
    private final WorkReferences references;
    private final WorkDelivery delivery;

    WorkService(TurnJournal journal, InputGuard guard, SessionService sessions, WorkInbox inbox, WorkMapper works, WorkTools workTools, ArchiveTools archives, HistoryWork history,
            ConversationMapper mapper, ChannelMapper channel, ConnectorMapper connectors, NoticeMapper notices,
            RuntimeSettings runtime, ModelCatalog models, ObjectMapper json, OriginMapper origins, WorkObservations observations,
            WorkTriggers triggers, WorkReferences references, WorkDelivery delivery) {
        this.triggers=triggers;
        this.references=references;
        this.delivery=delivery;
        this.origins = origins;
        this.observations = observations;
        this.journal = journal;
        this.guard = guard;
        this.sessions = sessions;
        this.inbox = inbox;
        this.works = works;
        this.workTools = workTools;
        this.archives = archives;
        this.history = history;
        this.mapper = mapper;
        this.channel = channel;
        this.connectors = connectors;
        this.notices = notices;
        this.runtime = runtime;
        this.models = models;
        this.json = json;
    }

    @Transactional
    public WorkView changeWorkQueue(String owner, UUID workId, UUID messageId, QueueChange change) {
        var item = inbox.ownWork(owner, workId);
        if (item.closed() || item.observation()) throw workConflict();
        Message moved = sessions.changeQueueLocked(owner, item.workerId(), messageId, change);
        if (moved != null) works.retargetInput(workId, moved.id(), moved.turnId(), moved.text());
        works.touch(workId);
        return inbox.workView(works.find(workId).orElseThrow());
    }

    @Transactional
    public WorkView setWorkReasoning(String owner, UUID workId, long version, String effort) {
        var item = inbox.ownWork(owner, workId);
        if (item.closed() || item.observation() || item.version() != version) throw workConflict();
        models.settings(new Choice(item.provider(), item.model()), effort);
        works.setReasoningEffort(workId, effort);
        return inbox.workView(works.find(workId).orElseThrow());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Session.WithDisclosure<List<WorkView>> workPage(String owner, UUID conversationId, boolean openOnly, boolean pendingOnly) {
        return new Session.WithDisclosure<>(workItems(owner, conversationId, openOnly, pendingOnly), mapper.workDisclosure(conversationId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<WorkView> workItems(String owner, UUID conversationId, boolean openOnly, boolean pendingOnly) {
        if (conversationId!=null) journal.ownedConversation(owner, conversationId, false);
        return inbox.workViews(works.list(owner,conversationId,openOnly || pendingOnly,pendingOnly), false);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WorkView viewWork(String owner, UUID id) {
        var item = works.find(id).orElseThrow(TurnJournal::notFound);
        if (!works.visible(owner,id)) throw notFound();
        return inbox.workView(item);
    }

    Optional<WorkTriggerMapper.Scope> triggerPolicy(Scope scope) {
        return works.worker(scope.conversationId()).filter(WorkAccess.Item::recurring)
                .map(item -> triggers.db().scopes(List.of(item)).get(item.id()));
    }

    boolean available(Scope scope) {
        if ("WORKER".equals(scope.entry()))
            return works.worker(scope.conversationId()).filter(w -> !w.observation() && "ACTIVE".equals(w.state())
                    && guard.validGrant(w)).isPresent();
        return works.accepts(scope.owner(),scope.turn().turnId());
    }

    private boolean visible(Turn turn, WorkAccess.Item item) {
        if (!item.originConversationId().equals(turn.conversationId()) || !guard.validGrant(item)) return false;
        return channel.ownerIngress(turn.turnId()) ? !item.ownerWeb() && works.sameDestination(item.id(),turn.turnId())
                : item.ownerWeb();
    }

    private Optional<Origin> authority(Turn turn, ToolRow row) {
        if (!channel.ownerIngress(turn.turnId()))
            return origins.web(turn.owner(),turn.conversationId(),turn.turnId(),row.operationId());
        return works.origin(turn.turnId(),row.step()).filter(id -> notices.directInput(turn.turnId(),id))
                .flatMap(id -> works.channelOrigin(turn.owner(),row.operationId(),id));
    }

    @Transactional
    public ToolProgress executeWorkTool(Turn work, Step step, String declared, String callId, JsonNode args, Supplier<String> stop) {
        // The frozen provider chooses the lock order. Verify the stored proposal under those locks.
        if (WorkTools.READ.equals(declared) || WorkTools.HISTORY.equals(declared) || WorkTools.CHECKPOINT.equals(declared) || WorkTools.scheduleTool(declared)
                || WorkTools.CHECK.equals(declared) || WorkTools.REPORT.equals(declared) || WorkTools.UPDATE.equals(declared))
            channel.lockConnections(work.owner());
        var scope=step.audience().scope();
        if (scope.personal()) {
            origins.lock(work.owner());
            // Serialize first delegation without making discovery, reads or ordinary turns create a MAIN.
            if (scope.webOwner() && "CHAT".equals(scope.entry())
                    && (WorkTools.ACCEPT.equals(declared) || WorkTools.RECURRING.equals(declared))
                    && scope.allowed() && works.accepts(work.owner(),work.turnId()) && workTools.valid(declared,args)
                    && mapper.findTool(work.turnId(),callId).filter(row -> row.tool().equals(declared)
                        && "PROPOSED".equals(row.state()) && authority(work,row).isPresent()).isPresent())
                origins.ensureMain(work.owner());
            else origins.lockMain(work.owner());
        }
        guard.lockToolScope(work);
        ToolRow row = mapper.findTool(work.turnId(), callId).orElseThrow();
        String name = row.tool();
        String reason = guard.toolDenial(work, step, row, stop.get(), !workTools.readOnly(name));
        if (reason==null && (!scope.allowed() || "CHAT".equals(scope.entry()) && !scope.webOwner()
                || !available(scope))) reason="WORK_ACCESS_CHANGED";
        if (reason == null && (!declared.equals(name) || workTools.find(works.entry(work.conversationId()), name)
                .filter(step.definitions()::contains).isEmpty())) reason = "TOOL_NOT_DECLARED";
        if (reason == null && WorkTools.scheduleTool(name) && channel.ownerIngress(work.turnId())
                && works.origin(work.turnId(),step.number()).filter(id -> scheduleAllowed(work,id)).isEmpty())
            reason = "SCHEDULE_AUTHORITY_REQUIRED";
        if (reason == null && !workTools.valid(name, args)) {
            if ("PROPOSED".equals(row.state()) && WorkTools.CHANGE_SCHEDULE.equals(name))
                return journal.settle(row,new Outcome("SKIPPED","TOOL_ARGUMENTS",json.createObjectNode()
                        .put("message","Only EDIT sets zone and triggers. Only MOVE sets moveTo. Only MOVE or SKIP may select targetAt. "
                                + "For all other actions use \"zone\":null,\"triggers\":null,\"targetAt\":null,\"moveTo\":null. Use unquoted JSON null.")));
            reason = "TOOL_ARGUMENTS";
        }
        if (reason==null && WorkTools.READ.equals(name) && "SUCCEEDED".equals(row.state())
                && !guard.currentOperations(work,List.of(row.operationId()))) reason="MATERIAL_UNAVAILABLE";
        if (!"PROPOSED".equals(row.state())) return reason == null ? journal.progress(row) : redacted(row, reason);
        if (reason != null) return journal.settle(row, new Outcome("SKIPPED", reason, null));
        return switch (name) {
            case WorkTools.ACCEPT, WorkTools.RECURRING, WorkTools.HISTORY -> authority(work,row)
                    .filter(Origin::canDelegate)
                    .map(origin -> acceptWork(work,step,row,args,origin))
                    .orElseGet(() -> journal.settle(row, new Outcome("SKIPPED", "WORK_ORIGIN_REQUIRED", null)));
            case WorkTools.MANAGE, WorkTools.CHANGE_SCHEDULE ->
                    manageWork(work, row, args, authority(work,row).map(Origin::messageId).orElse(null));
            case WorkTools.READ -> works.find(WorkTools.id(args))
                    .filter(item -> visible(work,item) && references.db().readable(item.id()))
                    .map(item -> journal.settle(row, new Outcome("SUCCEEDED", null, json.valueToTree(inbox.workView(item, true)))))
                    .orElseGet(() -> journal.settle(row, new Outcome("SKIPPED", "WORK_NOT_VISIBLE", null)));
            case WorkTools.CHECKPOINT, WorkTools.CHECK, WorkTools.SCHEDULE, WorkTools.WAIT, ChannelTools.ASK_OWNER, WorkTools.REPORT, WorkTools.UPDATE, WorkTools.HAND_BACK ->
                    reportWork(work, works.worker(work.conversationId()).orElseThrow(), row, args);
            default -> throw new IllegalStateException("Unexpected work tool");
        };
    }

    boolean scheduleAllowed(Turn turn, UUID origin) {
        return channel.ownerTurnAllowed(turn.turnId()) && notices.directInput(turn.turnId(),origin)
                && (channel.groupOrigin(turn.turnId()).isEmpty() || channel.forTurn(turn.owner(),turn.turnId())
                .flatMap(c -> channel.permissions(turn.owner(),c.id()))
                .filter(p -> p.canInitiate() && p.directSend()).isPresent());
    }

    private ToolProgress acceptWork(Turn main, Step step, ToolRow row, JsonNode args, Origin origin) {
        boolean observe=args.hasNonNull("observation");
        if (observe && (!"OWNER_WEB".equals(origin.destinationKind())
                || !observations.available(main.owner(),origin.conversationId(),args.path("observation"),main.choice().provider()+"/"+main.choice().model())))
            return journal.settle(row,new Outcome("SKIPPED","OBSERVATION_NOT_AUTHORIZED",null));
        ArchiveTools.Grant range=null;
        if (row.tool().equals(WorkTools.HISTORY)) {
            try {
                range=archives.resolve(main.owner(),main.conversationId(),"MAIN",json.createObjectNode()
                        .put("kind","MESSAGES").put("thread",args.path("thread").asString())
                        .put("from",args.path("from").asString()).put("until",args.path("until").asString()));
                var target=range.resource();
                if (target==null || range.query().from()==null || range.query().until()==null
                        || channel.privateOrigin(main.turnId()).filter(id -> !id.equals(target)).isPresent())
                    throw new IllegalArgumentException();
            } catch (IllegalArgumentException | java.util.NoSuchElementException invalid) {
                return journal.settle(row,new Outcome("SKIPPED","CHECK_HISTORY_SCOPE_AND_ARGUMENTS",null));
            }
        }
        boolean recurring = row.tool().equals(WorkTools.RECURRING);
        WorkSchedule schedule=null;
        OffsetDateTime next=null;
        var selection=WorkTriggers.Selection.empty();
        if (recurring) {
            schedule=WorkSchedule.from(args).orElse(null);
            if (schedule==null) return journal.settle(row,new Outcome("SKIPPED","CHECK_SCHEDULE",null));
            try {
                schedule.checkCadence(args.hasNonNull("fixedText"));
                next=schedule.next(OffsetDateTime.now());
            } catch (WorkRejection invalid) {
                return journal.settle(row,new Outcome("SKIPPED","CHECK_SCHEDULE",
                        json.createObjectNode().put("message",invalid.getReason())));
            }
            if (next==null && (!schedule.triggers().isEmpty() || !args.hasNonNull("scope")))
                return journal.settle(row,new Outcome("SKIPPED","CHECK_SCHEDULE",null));
            if (args.hasNonNull("scope")) {
                var resolved=triggers.resolve(main,step,origin,args.path("scope"),next);
                if (resolved.isEmpty()) return journal.settle(row,new Outcome("SKIPPED","CHECK_TRIGGER_SCOPE",null));
                selection=resolved.get();
            }
        }
        UUID id = UUID.randomUUID();
        String title = args.path("title").asString();
        String goal = args.path("goal").asString();
        Session conversation = works.createWorker(UUID.randomUUID(),origin.mainId(),title);
        UUID first = recurring || observe ? null : sessions.deliver(
                new Input(conversation.id(), "WORKER", main.owner(), main.choice(),
                        "Accepted assignment. Goal and limits:\n" + goal, id), Optional.empty()).turnId();
        works.create(id,conversation.id(),origin,title,goal,first,recurring || observe ? "WAITING" : "ACTIVE",
                recurring ? main.settings().reasoningEffort() : null);
        if (observe) observations.follow(main.owner(),id,args.path("observation"));
        if (recurring) {
            works.addSchedule(id, schedule, next, args.path("fixedText").asString(null));
            if (next!=null) inbox.scheduled(next);
            triggers.bind(id,selection);
        }
        if ("CHANNEL".equals(origin.destinationKind())) {
            if (channel.bindWorkDestination(id)==0 && recurring) throw workConflict("定时任务的回送会话已失效");
        }
        if (range!=null) history.bind(id,range);
        return journal.settle(row, workOutcome(works.worker(conversation.id()).orElseThrow()));
    }

    @Transactional
    public WorkView changeSchedule(String owner, UUID id, WorkSchedule.Change change) {
        var item = inbox.ownWork(owner, id);
        changeScheduleLocked(owner, item, change);
        return inbox.workView(works.find(id).orElseThrow());
    }

    private void changeScheduleLocked(String owner, WorkAccess.Item item, WorkSchedule.Change change) {
        if (change.operationId() == null || change.action() == null) throw workError("缺少周期任务操作");
        UUID id = item.id();
        if (!item.recurring()) throw workConflict("此事项没有日程安排");
        if (change.action() == WorkSchedule.Action.PAUSE || change.action() == WorkSchedule.Action.RESUME) {
            controlWorkLocked(owner, item, new WorkCommand(change.operationId(), change.version(),
                    WorkAction.valueOf(change.action().name()), null, null), true);
            return;
        }
        String fingerprint = digest(json.writeValueAsString(change));
        if (alreadyApplied(id, change.operationId(), fingerprint)) return;
        if (item.closed() || item.version() != change.version()) throw workConflict();
        switch (change.action()) {
            case CANCEL -> withdraw(owner,item);
            case STOP -> stopRun(item);
            default -> inbox.changeSchedule(owner,item,change);
        }
        works.record(id, change.operationId(), fingerprint);
    }

    private ToolProgress manageWork(Turn main, ToolRow row, JsonNode args, UUID origin) {
        if (!references.matches(main,WorkTools.id(args)))
            return journal.settle(row,new Outcome("SKIPPED","WORK_REFERENCE_CHANGED",null));
        var visible = works.find(WorkTools.id(args)).filter(item -> visible(main,item));
        if (origin == null || visible.isEmpty()) return journal.settle(row, new Outcome("SKIPPED", "WORK_NOT_VISIBLE", null));
        journal.lock(visible.get().workerId());
        var item = works.find(visible.get().id()).orElseThrow();
        String action = args.path("action").asString();
        long version = args.path("version").asLong();
        boolean schedule = WorkTools.CHANGE_SCHEDULE.equals(row.tool());
        try {
            if (schedule) {
                changeScheduleLocked(main.owner(), item, WorkSchedule.change(row.operationId(),args));
            } else if (action.equals("revise")) {
                revise(item,version,row.operationId(),origin,args.path("text").asString());
            } else if (action.equals("withdraw")) {
                if (item.version() != version || item.closed())
                    return journal.settle(row, new Outcome("SKIPPED", "WORK_VERSION_CHANGED", null));
                withdraw(main.owner(),item);
            } else {
                if (works.returnedBy(origin, item.id()))
                    return journal.settle(row, new Outcome("SKIPPED", "WORK_INPUT_CONFLICT", null));
                WorkAction command = action.equals("reply") ? WorkAction.STEER : WorkAction.valueOf(action.toUpperCase(java.util.Locale.ROOT));
                String text = args.path("text").asString();
                if ((command == WorkAction.PAUSE || command == WorkAction.RESUME) && text.isBlank()) text = null;
                if (item.question()!=null && text!=null && channel.groupOrigin(main.turnId()).isPresent())
                    return journal.settle(row,new Outcome("SKIPPED","PRIVATE_ANSWER_REQUIRED",null));
                controlWorkLocked(main.owner(), item, new WorkCommand(origin, version, command, text, null), false);
            }
        } catch (WorkRejection rejected) {
            return journal.settle(row, new Outcome("SKIPPED", schedule ? "CHECK_SCHEDULE" : "WORK_STATE_CHANGED",
                    json.createObjectNode().put("version", item.version()).put("state", item.state()).put("message", rejected.getReason())));
        }
        return journal.settle(row, workOutcome(works.find(item.id()).orElseThrow()));
    }

    private void revise(WorkAccess.Item item,long version,UUID operation,UUID ownerMessage,String text) {
        if (item.version()!=version || !item.recurring() || item.closed()) throw workConflict();
        if ("ACTIVE".equals(item.state()) || !works.liveTurns(item.workerId()).isEmpty())
            throw workConflict("请先停止当前执行或等待它结束");
        if (item.question()!=null || works.awaitingReview(item.workerId()))
            throw workConflict("请先处理待确认的操作");
        if (works.fixedText(item.id()).isPresent() && !Session.validText(text,2000))
            throw workError("固定提醒最多 2000 字");
        if (item.nextAt()==null && !triggers.db().events(item.id()))
            throw workConflict("请先设置后续时间或来源");
        if (triggers.db().revise(item.id(),version,operation,ownerMessage,text)!=1) throw workConflict();
        works.clearAlarm(item.id());
        notices.stopWork(item.id());
        connectors.stopForWork(item.workerId());
    }

    private ToolProgress reportWork(Turn worker, WorkAccess.Item item, ToolRow row, JsonNode args) {
        String question = args.path("question").asString(null);
        String eventKey = args.path("eventKey").asString(null);
        String report = args.path("text").asString(null);
        long version = item.version() + 1;
        var reading=history.progress(item.workerId());
        if (reading.isPresent() && WorkTools.CHECKPOINT.equals(row.tool())) {
            if (history.checkpoint(item.id(),worker.turnId(),args.path("note").asString())!=1)
                return journal.settle(row,new Outcome("SKIPPED","READ_BATCH_BEFORE_CHECKPOINT",null));
            var progress=journal.settle(row,new Outcome("SUCCEEDED",null,json.createObjectNode().put("saved",true)));
            journal.skipUnstarted(worker.turnId(),"WORK_REPORTED");
            journal.endTurn(worker.turnId(),"COMPLETED","WORK_REPORTED");
            inbox.receive(item,worker.owner(),"reading",row.operationId().toString(),
                    "Reading checkpoint saved. Continue the assignment from its current coverage.",true);
            return progress;
        }
        if (WorkTools.CHECKPOINT.equals(row.tool()) || (reading.isPresent() && WorkTools.SCHEDULE.equals(row.tool())))
            return journal.settle(row,new Outcome("SKIPPED","CHECK_WORK_SCOPE",null));
        if (reading.isPresent() && (WorkTools.REPORT.equals(row.tool()) || WorkTools.UPDATE.equals(row.tool()))) {
            if (!reading.get().finished())
                return journal.settle(row,new Outcome("SKIPPED","READING_NOT_FINISHED",null));
            if (works.awaitingReview(item.workerId()))
                return journal.settle(row,new Outcome("SKIPPED","WAIT_FOR_CONNECTOR_REVIEW",null));
        }
        if (item.recurring() && (question!=null || WorkTools.HAND_BACK.equals(row.tool()))
                && triggers.db().restrictions(item.id()).requiresMembers())
            return journal.settle(row,new Outcome("SKIPPED","CHECK_CONDITION_FIRST",null));
        String ending="WORK_REPORTED";
        switch (row.tool()) {
            case WorkTools.SCHEDULE -> {
                OffsetDateTime due;
                try { due = OffsetDateTime.parse(args.path("at").asString()); }
                catch (java.time.DateTimeException invalid) {
                    return journal.settle(row,new Outcome("SKIPPED","INVALID_WAKE_TIME",null));
                }
                if (!triggers.db().followUp(item.id(),due))
                    return journal.settle(row,new Outcome("SKIPPED","WAKE_SCOPE_OR_BUDGET",null));
                if (works.schedule(row.operationId(),item.id(),due,args.path("reason").asString())!=1)
                    return journal.settle(row,new Outcome("SKIPPED","INVALID_OR_PENDING_WAKE",null));
                inbox.scheduled(due);
                works.transition(item.id(),"WAITING",null,null,worker.turnId());
            }
            case WorkTools.WAIT, ChannelTools.ASK_OWNER -> {
                if (item.recurring() && eventKey!=null && triggers.db().scoped(item.workerId()))
                    return journal.settle(row,new Outcome("SKIPPED","CHECK_TRIGGER_SCOPE",
                            json.createObjectNode().put("message","Existing event sources and calendar remain armed. Use JSON null for eventKey.")));
                if (question == null && eventKey == null && !item.recurring())
                    return journal.settle(row, new Outcome("SKIPPED", "TOOL_ARGUMENTS", null));
                if (question==null && eventKey==null) {
                    ending="WORK_QUIET";
                    finishRun(item,worker,false,false);
                } else works.transition(item.id(), "WAITING", question, eventKey, worker.turnId());
                if (question != null) {
                    works.publish(row.operationId(), item.id(), version, "QUESTION", question);
                }
            }
            case WorkTools.CHECK -> {
                var check=WorkCheck.parse(args);
                if (!item.recurring() || !triggers.db().scoped(item.workerId())
                        || !triggers.db().validCheck(item.id(),check)
                        || "MISSING".equals(check.condition()) && !triggers.db().missingAtDeadline(item.id(),worker.turnId()))
                    return journal.settle(row,new Outcome("SKIPPED","CHECK_CURRENT_EVIDENCE",null));
                boolean repeated="MATCH".equals(check.condition()) && triggers.db().changesOnly(item.id())
                        && triggers.db().notified(item.id());
                boolean publish=check.text()!=null && !repeated;
                boolean quiet=publish && delivery.quiet(item.id());
                finishRun(item,worker,quiet,check.finish() && !quiet);
                boolean sent=publish && delivery.publish(item,worker,row.operationId(),check.finding());
                triggers.db().remember(item.id(),worker.turnId(),check.condition(),check.coverage(),
                        check.note(),check.basis(),sent || repeated);
                if (check.instance()!=null && "MATCH".equals(check.condition()) && !quiet
                        && triggers.db().confirmed(item.id(),check.instance())!=1) throw workConflict();
                if (!sent) ending=quiet ? "WORK_MUTED" : check.reason();
            }
            case WorkTools.REPORT, WorkTools.UPDATE -> {
                if (item.recurring() && triggers.db().checkRequired(item.id()))
                    return journal.settle(row,new Outcome("SKIPPED","CHECK_CONDITION_FIRST",null));
                boolean quiet=item.recurring() && delivery.quiet(item.id());
                finishRun(item,worker,quiet || !item.recurring() && row.tool().equals(WorkTools.UPDATE),false);
                if (!delivery.publish(item,worker,row.operationId(),report))
                    ending=quiet ? "WORK_MUTED" : "WORK_QUIET";
            }
            case WorkTools.HAND_BACK -> {
                var human = works.latestHuman(item.id(), worker.turnId());
                if (human.isEmpty()) return journal.settle(row, new Outcome("SKIPPED", "WORK_ORIGIN_REQUIRED", null));
                UUID source=item.originConversationId();
                sessions.deliver(new Input(source,works.entry(source),worker.owner(),worker.choice(),human.get().text(),
                        row.operationId()),Optional.empty());
                works.transition(item.id(), "WAITING", null, item.eventKey(), worker.turnId());
                works.publish(row.operationId(), item.id(), version, "HAND_BACK", report);
                if (!item.ownerWeb()) channel.queueWorkNotice(row.operationId(), worker.turnId());
            }
            default -> throw new IllegalStateException("Unexpected worker report");
        }
        var progress = journal.settle(row, workOutcome(works.find(item.id()).orElseThrow()));
        journal.skipUnstarted(worker.turnId(), "WORK_REPORTED");
        journal.endTurn(worker.turnId(), "COMPLETED", ending);
        var updated=works.find(item.id()).orElseThrow();
        if (!updated.closed() && updated.question()==null && !works.pending(item.id()).isEmpty())
            inbox.drain(updated,worker.owner());
        return progress;
    }

    private boolean waiting(WorkAccess.Item item) {
        return item.recurring() && (item.nextAt()!=null || item.wakeAt()!=null || triggers.db().events(item.id()));
    }

    private void finishRun(WorkAccess.Item item, Turn worker, boolean retain, boolean finish) {
        boolean more=works.liveTurns(item.workerId()).stream().anyMatch(id -> !id.equals(worker.turnId()));
        String state=more ? "ACTIVE" : !finish && (retain || waiting(item)) ? "WAITING" : "COMPLETED";
        works.transition(item.id(),state,null,"COMPLETED".equals(state) ? null : item.eventKey(),worker.turnId());
        if ("COMPLETED".equals(state)) closeOutputs(item);
    }

    private void closeOutputs(WorkAccess.Item item) {
        works.clearAlarm(item.id());
        notices.stopWork(item.id());
        connectors.stopForWork(item.workerId());
        channel.invalidateWatchedReplies(item.id());
    }

    private void stopRun(WorkAccess.Item item) {
        if (!"ACTIVE".equals(item.state())) throw workConflict("当前没有正在执行的检查");
        var active=works.liveTurns(item.workerId());
        UUID target=item.activeTurnId()!=null ? item.activeTurnId()
                : active.stream().findFirst().orElseThrow(() -> workConflict("本次检查已结束"));
        journal.cancelLocked(mapper.findScopedTurn(item.workerId(),target).orElseThrow(),null,"WORK_STOPPED");
        triggers.db().cancelPending(target);
        works.clearRecheck(item.id());
        var successor=active.stream().filter(id -> !target.equals(id)).findFirst();
        var state=successor.isPresent() ? "ACTIVE" : waiting(item) ? "WAITING" : "COMPLETED";
        works.transition(item.id(),state,null,item.eventKey(),successor.orElse(target));
        if ("COMPLETED".equals(state)) closeOutputs(item);
    }

    @Transactional
    public void expireTriggers(String owner) {
        for (UUID id : triggers.db().expired(owner)) {
            var item=inbox.lockVisibleWork(owner,id).orElse(null);
            if (item==null || item.closed()) continue;
            for (var turn : works.liveTurns(item.workerId()))
                journal.cancelLocked(mapper.findScopedTurn(item.workerId(),turn).orElseThrow(),null,"WORK_EXPIRED");
            works.transition(id,"COMPLETED",null,null,item.lastTurnId());
            closeOutputs(item);
        }
    }

    @Transactional
    public WorkView replyWork(String owner, UUID id, WorkReply reply) {
        var item = inbox.ownWork(owner, id);
        if (reply.operationId() == null || !Session.validText(reply.text(), 6000)) throw workError("请输入有效答复");
        String sourceId = reply.operationId().toString();
        var prior = works.input(id, "human", sourceId);
        if (prior.isPresent()) {
            if (!prior.get().text().equals(reply.text())) throw workConflict();
            return inbox.workView(item);
        }
        if (item.observation() || reply.version() != item.version() || item.closed() || item.question() == null) throw workConflict();
        if (item.state().equals("PAUSED")) throw workConflict();
        inbox.receive(item, owner, "human", sourceId, reply.text(), true);
        return inbox.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView withdrawWork(String owner, UUID id, long version) {
        var item = inbox.lockVisibleWork(owner,id).orElseThrow(TurnJournal::notFound);
        if (item.state().equals("WITHDRAWN")) return inbox.workView(item);
        if (version != item.version() || item.closed()) throw workConflict();
        withdraw(owner,item);
        return inbox.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView workEvent(String owner, UUID id, WorkEvent event) {
        var item = inbox.ownWork(owner, id);
        if (!Session.validText(event.eventId(), 128) || !Session.validText(event.text(), 6000)
                || !Session.validText(event.eventKey(), 120)) throw workError("事件参数无效");
        var prior = works.input(id, "fixture:" + event.eventKey(), event.eventId());
        if (prior.isPresent()) {
            if (!prior.get().text().equals(event.text())) throw workConflict();
            return inbox.workView(item);
        }
        if (item.observation() || item.closed() || !event.eventKey().equals(item.eventKey())) throw workConflict();
        inbox.receive(item, owner, "fixture:" + event.eventKey(), event.eventId(), event.text(), item.question() == null && !item.state().equals("PAUSED"));
        return inbox.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView resumeWork(String owner, UUID id, long version) {
        var item = inbox.ownWork(owner, id);
        if (item.observation() || item.version() != version || !item.state().equals("ACTIVE")
                || !Set.of("FAILED", "INTERRUPTED", "COMPLETED").contains(item.turnState())) throw workConflict();
        Receipt receipt = sessions.deliver(new Input(item.workerId(), "WORKER", owner, new Choice(item.provider(), item.model()),
                "The user resumed this work. Continue with the existing facts and receipts.", UUID.randomUUID()), Optional.empty());
        mapper.setRecovery(receipt.turnId(), item.lastTurnId());
        works.transition(id, "ACTIVE", null, item.eventKey(), receipt.turnId());
        return inbox.workView(works.find(id).orElseThrow());
    }

    @Transactional
    public WorkView controlWork(String owner, UUID id, WorkCommand input) {
        var item = inbox.ownWork(owner, id);
        controlWorkLocked(owner, item, input, true);
        return inbox.workView(works.find(id).orElseThrow());
    }

    private boolean alreadyApplied(UUID id, UUID operationId, String fingerprint) {
        var existing = works.command(id, operationId);
        if (existing.isEmpty()) return false;
        if (!existing.get().equals(fingerprint)) throw workConflict();
        return true;
    }

    private void controlWorkLocked(String owner, WorkAccess.Item item, WorkCommand input, boolean fromCard) {
        if (input.operationId() == null || input.action() == null || input.version() == null) {
            throw workError("缺少事项操作、标识或版本");
        }
        boolean offersText = input.action() == WorkAction.RESUME || input.action() == WorkAction.PAUSE;
        if (item.observation() && (!offersText || input.text()!=null))
            throw workError("只读观察仅可暂停、恢复、调整范围或停止");
        if ((!offersText || input.text() != null) && !Session.validText(input.text(), 6000)) {
            throw workError("请输入有效的事项要求");
        }
        if (input.targetTurnId() != null && input.action() != WorkAction.INTERRUPT_AND_SEND) {
            throw workError("只有打断后继续需要指定正在处理的轮次");
        }
        String fingerprint = digest(json.writeValueAsString(java.util.Arrays.asList(input.action(), input.text(), input.targetTurnId())));
        if (alreadyApplied(item.id(), input.operationId(), fingerprint)) return;
        if (item.version() != input.version() || item.state().equals("WITHDRAWN")) throw workConflict();
        if (input.text()!=null && !input.text().isBlank()) works.clearAlarm(item.id());

        Snapshot running = mapper.findRunning(item.workerId()).orElse(null);
        switch (input.action()) {
            case PAUSE -> {
                if (item.state().equals("COMPLETED")) throw workConflict();
                if (!item.state().equals("PAUSED")) {
                    notices.stopWork(item.id());
                    works.clearRecheck(item.id());
                    UUID active = running == null ? item.lastTurnId() : running.id();
                    if (item.state().equals("ACTIVE"))
                        active = stopScheduledCheck(item, active);
                    works.pause(item.id(), active);
                    channel.invalidateWatchedReplies(item.id());
                    if (running != null) journal.cancelLocked(running, null, "WORK_PAUSED");
                }
            }
            case RESUME -> {
                if (!item.state().equals("PAUSED")) throw workConflict();
                if (!channel.workDestinationCurrent(item.id())) throw workConflict("来源或回送会话授权已失效");
                if (item.observation()) {
                    observations.resume(owner,item.id());
                    works.transition(item.id(),"WAITING",null,null,item.lastTurnId());
                } else resumePaused(owner, item, input);
            }
            case STEER -> {
                if (item.state().equals("PAUSED")) {
                    saveHumanInput(item, input);
                    works.touch(item.id());
                } else {
                    acceptWorkInput(owner, item, input, running, null);
                    if (item.question() != null && !works.pending(item.id()).isEmpty()) {
                        inbox.drain(works.find(item.id()).orElseThrow(), owner);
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
        if (input.action()==WorkAction.PAUSE || input.action()==WorkAction.STEER
                || input.action()==WorkAction.INTERRUPT_AND_SEND) connectors.stopForWork(item.workerId());
        works.record(item.id(), input.operationId(), fingerprint);
    }

    // The worker lock serializes pause with admission. A queued calendar trigger may precede
    // a separate human turn, so checking just lastTurnId would replay the trigger on resume.
    private UUID stopScheduledCheck(WorkAccess.Item item, UUID active) {
        var scheduled = works.scheduleTurns(item.id(), active);
        for (UUID id : scheduled) {
            var turn = mapper.findScopedTurn(item.workerId(), id).orElseThrow();
            if (turn.state().equals("QUEUED")) journal.cancelLocked(turn, null, "WORK_PAUSED");
        }
        if (!scheduled.contains(active)) return active;
        for (UUID id : works.liveTurns(item.workerId())) if (!id.equals(active)) return id;
        // Restore the calendar wait, not recovery of an old automatic check.
        works.transition(item.id(), "WAITING", item.question(), item.eventKey(), active);
        return active;
    }

    private void saveHumanInput(WorkAccess.Item item, WorkCommand input) {
        String key = input.operationId().toString();
        if (works.register(item.id(), "human", key, input.text(), item.version()) == 0) throw workConflict();
    }

    private void acceptWorkInput(String owner, WorkAccess.Item item, WorkCommand input, Snapshot destination, Snapshot replaced) {
        saveHumanInput(item, input);
        if (replaced != null) journal.cancelLocked(replaced, null, "WORK_REPLACED");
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

    private Receipt appendWorkInput(String owner, WorkAccess.Item item, String text, UUID operation, Snapshot destination) {
        return sessions.deliver(new Input(item.workerId(), "WORKER", owner, new Choice(item.provider(), item.model()),
                text, operation), Optional.ofNullable(destination));
    }

    private void resumePaused(String owner, WorkAccess.Item item, WorkCommand input) {
        // The ordinary grace window and read-only catch-up never include a user pause.
        if (item.wakeAt()!=null && works.skipElapsedAlarm(item.id())>0) item=works.find(item.id()).orElseThrow();
        if (item.recurring()) {
            var schedule=item.schedule().orElseThrow();
            var now=OffsetDateTime.now();
            if (!schedule.paused() && schedule.nextAt()!=null && !schedule.nextAt().isAfter(now)) {
                inbox.recordRun(owner,item,schedule,"MISSED",now);
                if (works.find(item.id()).orElseThrow().closed()) return;
            }
        }
        if (input.text() != null) saveHumanInput(item, input);
        List<WorkMapper.Inbox> pending = works.pending(item.id());
        boolean instructed = pending.stream().anyMatch(message -> message.source().equals("human"));
        if (item.lastTurnId()==null || "WAITING".equals(item.pausedFrom()) && !instructed) {
            works.transition(item.id(), "WAITING", item.question(), item.eventKey(), item.lastTurnId());
            if ((item.question()==null || instructed) && !pending.isEmpty()) inbox.drain(works.find(item.id()).orElseThrow(), owner);
            return;
        }
        var stopped = mapper.findScopedTurn(item.workerId(), item.lastTurnId()).orElseThrow();
        Snapshot next = stopped.state().equals("QUEUED") ? stopped : null;
        if (next == null && !instructed && !"WORK_PAUSED".equals(stopped.reason())
                && !works.liveTurns(item.workerId()).isEmpty()) {
            works.transition(item.id(), "ACTIVE", null, item.eventKey(), item.lastTurnId());
            if (!pending.isEmpty()) inbox.drain(works.find(item.id()).orElseThrow(), owner);
            return;
        }
        if (next == null) {
            long sequence = mapper.nextMessageSequence(item.workerId());
            Choice choice = new Choice(item.provider(), item.model());
            UUID successor = journal.createTurn(item.workerId(), "WORKER",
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

    private void withdraw(String owner, WorkAccess.Item item) {
        if (item.observation()) observations.stop(owner,item.id());
        closeOutputs(item);
        works.transition(item.id(), "WITHDRAWN", null, null, item.lastTurnId());
        for (UUID turn : works.liveTurns(item.workerId())) {
            mapper.cancelUnfinishedCalls(turn, "WORK_WITHDRAWN");
            journal.skipUnstarted(turn, "WORK_WITHDRAWN");
            journal.endTurn(turn, "CANCELLED", "WORK_WITHDRAWN");
        }
    }

    private Outcome workOutcome(WorkAccess.Item item) {
        var receipt = json.createObjectNode().put("workId", item.id().toString())
                .put("version", item.version()).put("state", item.state());
        item.schedule().ifPresent(schedule -> receipt.set("schedule", json.valueToTree(schedule.view(item, null))));
        if (item.recurring()) {
            receipt.put("destination",item.destinationKind());
            var scope=triggers.db().scopes(List.of(item)).get(item.id());
            if (scope!=null) receipt.set("scope",json.valueToTree(scope));
            if (item.ownerWeb() && triggers.db().events(item.id()))
                receipt.set("sources",json.valueToTree(channel.watchSources(List.of(item.id()))));
        }
        return new Outcome("SUCCEEDED", null, receipt);
    }
}
