package com.linkmind.conversation.work;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.ConversationMapper.QueueItem;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.turn.Turn.ReasoningPart;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public record WorkView(UUID id, String title, String state, long version, String question, String eventKey,
                           String turnState, String reason, UUID activeTurnId, List<Delivery> deliveries,
                           List<ToolProgress> receipts, List<Activity> activity,
                           List<InputStatus> inputs, List<QueueItem> queue, String provider, String model,
                           String reasoningEffort, List<ReasoningPart> reasoning, List<ChannelMapper.WatchSource> sources,
                           List<ChannelMapper.WatchEvent> questionSources, OffsetDateTime wakeAt, Reading reading,
                           Schedule schedule, UUID originConversationId, UUID originMessageId, boolean observation,
                           String destinationKind, String goal, WorkTriggerMapper.Scope scope, List<Run> runs) {
    public record Run(@JsonIgnore UUID workId, String id, OffsetDateTime scheduledFor, OffsetDateTime at,
                      String status, String source) {}
    public record Schedule(long revision, List<Integer> days, String time, String zone, OffsetDateTime nextAt,
                           OffsetDateTime lastScheduledFor, OffsetDateTime lastAt, String lastStatus,
                           List<CalendarTrigger> triggers, List<WorkSchedule.Move> moves,
                           boolean paused, List<OffsetDateTime> upcoming) {}
    public record Reading(OffsetDateTime from,OffsetDateTime until,int batches,long messages,
                          boolean finished,boolean partial,boolean current,boolean awaitingReview) {}
    public record Delivery(@JsonIgnore UUID workId, UUID id, long version, String kind, String text, OffsetDateTime createdAt,
                           ResultLink result) {
        @org.apache.ibatis.annotations.AutomapConstructor
        public Delivery(UUID workId, UUID id, long version, String kind, String text, OffsetDateTime createdAt) {
            this(workId,id,version,kind,text,createdAt,null);
        }
    }
    public record InputStatus(@JsonIgnore UUID workId, String sourceId, String text, UUID turnId, String status) {}
    public record Activity(@JsonIgnore UUID workId, UUID id, UUID turnId, String text) {}
    public enum WorkAction { STEER, QUEUE, INTERRUPT_AND_SEND, PAUSE, RESUME }
    public record WorkCommand(UUID operationId, Long version, WorkAction action, String text, UUID targetTurnId) {}
    public record WorkReply(UUID operationId, long version, String text) {}
    public record WorkEvent(String eventKey, String eventId, String text) {}

    public static WorkRejection workConflict() {
        return workConflict("事项已变化，请读取最新进展后再操作");
    }

    public static WorkRejection workConflict(String text) {
        return new WorkRejection(HttpStatus.CONFLICT, text);
    }

    public static WorkRejection workError(String text) {
        return new WorkRejection(HttpStatus.BAD_REQUEST, text);
    }

    public static final class WorkRejection extends ResponseStatusException {
        WorkRejection(HttpStatus status, String message) {
            super(status, message);
        }
    }
}
