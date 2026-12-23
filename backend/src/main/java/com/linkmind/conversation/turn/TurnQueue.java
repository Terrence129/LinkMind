package com.linkmind.conversation.turn;

import com.linkmind.conversation.ConversationMapper;
import com.linkmind.conversation.RuntimeSettings;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.turn.Turn.Snapshot;
import com.linkmind.conversation.turn.Turn.Transition;
import com.linkmind.memory.dreaming.DreamingJobs;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelCatalog.Settings;
import com.linkmind.model.ModelCatalog;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class TurnQueue {
    public static final int CAPACITY = 8;
    private final ConversationMapper mapper;
    private final ObjectMapper json;
    private final ModelCatalog models;
    private final int leaseSeconds;
    private final RuntimeSettings runtime;
    private final TurnJournal journal;
    private final OriginMapper origins;
    private final DreamingJobs dreaming;

    TurnQueue(ConversationMapper mapper, ObjectMapper json, ModelCatalog models,
              @Value("${linkmind.runtime.lease-seconds}") int leaseSeconds, RuntimeSettings runtime,
              TurnJournal journal, DreamingJobs dreaming, OriginMapper origins) {
        this.mapper = mapper;
        this.json = json;
        this.models = models;
        this.leaseSeconds = leaseSeconds;
        this.runtime = runtime;
        this.journal = journal;
        this.origins = origins;
        this.dreaming = dreaming;
        if (leaseSeconds < 3) throw new IllegalArgumentException("Invalid runtime.lease-seconds");
    }

    public boolean hasQueuedTurns() {
        return mapper.hasQueuedTurns();
    }

    @Transactional
    public Optional<Turn> claim(Set<String> owners, UUID worker) {
        // Serialize only admission. Read committed needs a fresh statement after acquiring the lock.
        if (!mapper.tryLockAdmission()) return Optional.empty();
        Optional<UUID> conversationId = mapper.lockNextQueuedConversation(owners, CAPACITY);
        if (conversationId.isEmpty()) return Optional.empty();
        UUID id = conversationId.get();
        // Recheck in a new statement after taking the same conversation lock used by submit and cancel.
        Optional<Turn> work = mapper.claimNextTurn(id, worker, leaseSeconds).map(turn -> new Turn(turn.id(), id,
                turn.owner(), new Choice(turn.provider(), turn.model()),
                runtime.bounded(turn.entry(), json.readValue(turn.configuration(), Settings.class)), turn.resumedFrom(), turn.webSearch()));
        work.ifPresent(item -> journal.appendEvent(item.turnId(), "state", new Transition("RUNNING", null)));
        return work;
    }

    @Transactional
    public UUID recover(String owner, UUID source, UUID operation) {
        if (operation == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少恢复操作标识");
        }
        // The Web button has no active turn for recoveryCandidates. Check its own audience
        // and the same live source dependencies before recording even a second recovery key.
        origins.lock(owner);
        UUID conversationId = journal.ownedTurn(owner, source).conversationId();
        Session conversation = journal.ownedConversation(owner, conversationId, true);
        Snapshot previous = mapper.findScopedTurn(conversationId, source).orElseThrow(TurnJournal::notFound);
        if (!origins.canContinue(owner, source) || !journal.channel().replyMemoryCurrent(source)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "来源或授权已变化，请重新提交问题");
        }
        if (mapper.findRecoveryOperation(conversation.id(), operation).filter(id -> !id.equals(source)).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该恢复标识已使用");
        }
        Optional<UUID> existing = mapper.findRecovery(source);
        if (existing.isPresent()) {
            mapper.saveRecoveryOperation(conversation.id(), operation, source, existing.get());
            return existing.get();
        }
        if (!previous.state().equals("INTERRUPTED")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "本轮不处于可恢复的中断状态");
        }
        Choice choice = new Choice(previous.provider(), previous.model());
        long sequence = mapper.nextMessageSequence(conversation.id());
        UUID resumed = journal.createTurn(conversation.id(), conversation.entry(), sequence, choice,
                runtime.snapshot(owner, choice, models.settings(choice, previous.reasoningEffort())), previous.webSearch());
        mapper.setRecovery(resumed, source);
        mapper.saveRecoveryOperation(conversation.id(), operation, source, resumed);
        return resumed;
    }

    public Turn refreshRecovery(Turn work) {
        if (work.resumedFrom()!=null) return work;
        var source = mapper.findScopedTurn(work.conversationId(),work.turnId()).map(Snapshot::resumedFrom);
        return source.map(id -> new Turn(work.turnId(),work.conversationId(),work.owner(),work.choice(),work.settings(),id,work.webSearch()))
                .orElse(work);
    }

    public Optional<Long> renew(Turn work, UUID worker) {
        return mapper.renewWorker(work.turnId(), worker, leaseSeconds);
    }

    public void release(Turn work, UUID worker) {
        mapper.releaseWorker(work.turnId(), worker);
    }

    @Transactional
    public boolean interruptOrphan(Set<String> owners) {
        var candidate = mapper.lockOrphan(owners);
        if (candidate.isEmpty()) {
            return false;
        }
        var orphan = candidate.get();
        if (orphan.state().equals("RUNNING")) {
            boolean uncertain = mapper.hasPendingNativeSteer(orphan.id());
            String reason = uncertain ? "MODEL_STEER_UNCERTAIN" : "WORKER_INTERRUPTED";
            journal.abort(orphan.id(), uncertain ? "FAILED" : "INTERRUPTED", reason);
        }
        journal.markMissingReceipts(orphan.id());
        mapper.clearOrphan(orphan.id());
        return true;
    }

    @Transactional
    public int pruneEvents(UUID scope) {
        return mapper.lockExpiredEvents(scope).map(id -> mapper.pruneEvents(id, 500)).orElse(0);
    }

    public int initializeRetention() {
        return mapper.initializeRetention(journal.replaySeconds());
    }

    @Transactional
    public void fail(Turn work, String reason) {
        journal.lock(work.conversationId());
        if (mapper.isRunning(work.turnId())) {
            if (mapper.hasPendingNativeSteer(work.turnId())) reason = "MODEL_STEER_UNCERTAIN";
            journal.abort(work.turnId(), "FAILED", reason);
        }
        journal.markMissingReceipts(work.turnId());
    }

    @Transactional
    public Snapshot cancel(String owner, UUID turnId, Long renderedThrough) {
        Snapshot turn = journal.ownedTurn(owner, turnId);
        journal.ownedConversation(owner, turn.conversationId(), true);
        dreaming.stopTurnImport(owner,turnId);
        journal.cancelLocked(journal.ownedTurn(owner, turnId), renderedThrough);
        return journal.ownedTurn(owner, turnId);
    }
}
