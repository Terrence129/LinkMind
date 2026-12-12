package com.linkmind.conversation;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.QueueItem;
import com.linkmind.conversation.Turn.ReasoningPart;
import com.linkmind.conversation.Turn.ToolProgress;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record WorkView(UUID id, String title, String state, long version, String question, String eventKey,
                           String turnState, String reason, UUID activeTurnId, List<WorkMapper.Delivery> deliveries,
                           List<ToolProgress> receipts, List<WorkMapper.Activity> activity,
                           List<WorkMapper.InputStatus> inputs, List<QueueItem> queue, String provider, String model,
                           String reasoningEffort, List<ReasoningPart> reasoning, List<ChannelMapper.WatchSource> sources,
                           List<ChannelMapper.WatchEvent> questionSources, OffsetDateTime wakeAt) {
    public enum WorkAction { STEER, QUEUE, INTERRUPT_AND_SEND, PAUSE, RESUME }
    public record WorkCommand(UUID operationId, Long version, WorkAction action, String text, UUID targetTurnId) {}
    public record WorkReply(UUID operationId, long version, String text) {}
    public record WorkEvent(String eventKey, String eventId, String text) {}

    static WorkRejection workConflict() {
        return workConflict("事项已变化，请读取最新进展后再操作");
    }

    static WorkRejection workConflict(String text) {
        return new WorkRejection(HttpStatus.CONFLICT, text);
    }

    static WorkRejection workError(String text) {
        return new WorkRejection(HttpStatus.BAD_REQUEST, text);
    }

    static final class WorkRejection extends ResponseStatusException {
        WorkRejection(HttpStatus status, String message) {
            super(status, message);
        }
    }
}
