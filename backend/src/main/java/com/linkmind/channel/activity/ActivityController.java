package com.linkmind.channel.activity;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.connector.execution.ConnectorActions;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.work.WorkInbox;
import com.linkmind.local.LocalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@RestController
public class ActivityController {
    private static final int PAGE_SIZE = 30;
    private final LocalAccess access;
    private final ConversationSchema schema;
    private final WorkInbox assignments;
    private final ChannelMapper inbox;
    private final ActivityMapper activity;
    private final ConnectorActions connectors;

    ActivityController(LocalAccess access, ConversationSchema schema, WorkInbox assignments,
                       ChannelMapper inbox, ActivityMapper activity, ConnectorActions connectors) {
        this.access = access;
        this.schema = schema;
        this.assignments = assignments;
        this.inbox = inbox;
        this.activity = activity;
        this.connectors = connectors;
    }

    @GetMapping("/api/activity/attention")
    Attention attention(HttpServletRequest request) {
        String owner = owner(request);
        return new Attention(assignments.workAttention(owner) + connectors.pendingCount(owner)
                + (inbox.connection(owner).isPresent() ? inbox.actionableQuestions(owner) + activity.noticeAttention(owner) : 0));
    }

    @GetMapping("/api/activity/records")
    Page records(HttpServletRequest request, @RequestParam(required = false) String app,
                 @RequestParam(required = false) UUID thread, @RequestParam(required = false) UUID work,
                 @RequestParam(defaultValue = "false") boolean pending,
                 @RequestParam(required = false) OffsetDateTime before, @RequestParam(required = false) UUID beforeId) {
        String owner = owner(request);
        if ((before == null) != (beforeId == null)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少记录分页位置");
        boolean configured = inbox.connection(owner).isPresent();
        if (pending && !configured) return new Page(List.of(), null);
        var rows = activity.records(owner, app, thread, work, pending, before, beforeId, PAGE_SIZE + 1);
        Cursor next = null;
        if (rows.size() > PAGE_SIZE) {
            rows = rows.subList(0, PAGE_SIZE);
            var last = rows.getLast();
            next = new Cursor(last.receivedAt(), last.id());
        }
        return new Page(rows.stream().map(row -> view(row, configured)).toList(), next);
    }

    @GetMapping("/api/activity/records/{id}")
    Record entry(HttpServletRequest request, @PathVariable UUID id) {
        String owner = owner(request);
        return activity.entry(owner, id).map(row -> view(row, inbox.connection(owner).isPresent()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到这条活动记录"));
    }

    @GetMapping("/api/activity/filters")
    Filters filters(HttpServletRequest request) {
        String owner = owner(request);
        return new Filters(activity.recordedThreads(owner), activity.recordedWork(owner),activity.applications(owner));
    }

    public static Record view(ActivityMapper.Entry row, boolean configured) {
        return new Record(row.id(), row.turn(), row.text(), row.decision(), row.decisionText(), row.sendState(),
                row.turnState(), configured && row.replyAllowed() && "ASK".equals(row.decision()), row.receivedAt(),
                row.application(), row.label(), row.threadId(), row.threadTitle(), row.threadKind(), row.workId(), row.workTitle(),row.reason(),row.retries());
    }

    private String owner(HttpServletRequest request) {
        String owner = access.requireOwner(request);
        try {
            schema.ensureReady();
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "活动暂不可用");
        }
        return owner;
    }

    record Attention(long pending) {}
    public record Record(UUID id, UUID turn, String text, String decision, String decisionText, String sendState,
                  String turnState, boolean canAnswer, OffsetDateTime receivedAt, String application, String label, UUID threadId,
                  String threadTitle, String threadKind, UUID workId, String workTitle, String reason, int retries) {}
    record Page(List<Record> entries, Cursor next) {}
    record Cursor(OffsetDateTime before, UUID beforeId) {}
    record Filters(List<ActivityMapper.ThreadRef> threads, List<ActivityMapper.WorkRef> work,List<ActivityMapper.App> applications) {}
}
