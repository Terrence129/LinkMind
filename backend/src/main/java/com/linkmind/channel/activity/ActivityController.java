package com.linkmind.channel.activity;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.OwnerContact;
import com.linkmind.connector.execution.ConnectorActions;
import com.linkmind.conversation.work.WorkInbox;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@RestController
public class ActivityController {
    private static final int PAGE_SIZE = 30;
    private final AccountAccess access;
    private final WorkInbox assignments;
    private final ChannelMapper inbox;
    private final ActivityMapper activity;
    private final ConnectorActions connectors;
    private final OwnerContact contact;

    ActivityController(AccountAccess access, WorkInbox assignments,
                       ChannelMapper inbox, ActivityMapper activity, ConnectorActions connectors,OwnerContact contact) {
        this.contact=contact;
        this.access = access;
        this.assignments = assignments;
        this.inbox = inbox;
        this.activity = activity;
        this.connectors = connectors;
    }

    @GetMapping("/api/activity/attention")
    Attention attention(HttpServletRequest request,@RequestParam(defaultValue="false") boolean foreground) {
        String owner = owner(request);
        if (foreground) contact.activeWeb(owner);
        return new Attention(assignments.workAttention(owner) + connectors.pendingCount(owner)
                + (!inbox.connections(owner).isEmpty() ? inbox.actionableQuestions(owner) + activity.noticeAttention(owner) : 0));
    }

    @GetMapping("/api/activity/records")
    Page records(HttpServletRequest request, @RequestParam(required = false) String app,
                 @RequestParam(required = false) UUID thread, @RequestParam(required = false) UUID work,
                 @RequestParam(defaultValue = "false") boolean pending,
                 @RequestParam(required = false) OffsetDateTime before, @RequestParam(required = false) UUID beforeId) {
        String owner = owner(request);
        if ((before == null) != (beforeId == null)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少记录分页位置");
        boolean configured = !inbox.connections(owner).isEmpty();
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
        var row = activity.entry(owner, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到这条活动记录"));
        var tools = row.turn() == null || "NOTICE".equals(row.decision()) || "PRIVATE".equals(row.decision())
                ? List.<ChannelMapper.ToolStatus>of() : inbox.toolStatuses(row.turn());
        return view(row, !inbox.connections(owner).isEmpty(), tools);
    }

    record Acknowledgement(long version, String state) {}

    @PostMapping("/api/activity/records/{id}/acknowledge")
    boolean acknowledge(HttpServletRequest request, @PathVariable UUID id, @RequestBody Acknowledgement input) {
        if (activity.acknowledge(owner(request), id, input.version(), input.state()) != 1)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "记录已变化，请刷新后再试");
        return true;
    }

    @GetMapping("/api/activity/filters")
    Filters filters(HttpServletRequest request) {
        String owner = owner(request);
        return new Filters(activity.recordedThreads(owner), activity.recordedWork(owner),activity.applications(owner));
    }

    public static Record view(ActivityMapper.Entry row, boolean configured) {
        return view(row, configured, List.of());
    }

    private static Record view(ActivityMapper.Entry row, boolean configured, List<ChannelMapper.ToolStatus> tools) {
        return new Record(row.id(), row.turn(), row.text(), row.decision(), row.decisionText(), row.sendState(),
                row.turnState(), configured && row.replyAllowed() && "ASK".equals(row.decision()), row.receivedAt(),
                row.application(), row.label(), row.threadId(), row.threadTitle(), row.threadKind(), row.workId(), row.workTitle(),row.reason(),row.retries(),
                row.voiceVerified(),row.voiceTotal(),row.sendDetail(),row.noticeKind(),tools);
    }

    private String owner(HttpServletRequest request) {
        return access.requireWorkspace(request, "活动暂不可用");
    }

    record Attention(long pending) {}
    public record Record(UUID id, UUID turn, String text, String decision, String decisionText, String sendState,
                  String turnState, boolean canAnswer, OffsetDateTime receivedAt, String application, String label, UUID threadId,
                  String threadTitle, String threadKind, UUID workId, String workTitle, String reason, int retries,
                  Integer voiceVerified, Integer voiceTotal,String sendDetail,String noticeKind,List<ChannelMapper.ToolStatus> tools) {}
    record Page(List<Record> entries, Cursor next) {}
    record Cursor(OffsetDateTime before, UUID beforeId) {}
    record Filters(List<ActivityMapper.ThreadRef> threads, List<ActivityMapper.WorkRef> work,List<ActivityMapper.App> applications) {}
}
