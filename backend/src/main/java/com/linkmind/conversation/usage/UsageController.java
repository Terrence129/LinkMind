package com.linkmind.conversation.usage;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.usage.UsageMapper.Call;
import com.linkmind.conversation.usage.UsageMapper.Group;
import com.linkmind.conversation.usage.UsageMapper.Window;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@RestController
record UsageController(AccountAccess access, ConversationSchema schema, UsageMapper usage) {
    private static final int PAGE_SIZE = 20;

    @GetMapping("/api/activity/usage")
    Report summary(HttpServletRequest request, @RequestParam LocalDate from, @RequestParam LocalDate through,
                   @RequestParam String zone, @RequestParam(defaultValue = "") String entry) {
        var scope = window(access.requireOwner(request), from, through, zone, entry);
        ensureReady();
        var groups = usage.summary(scope);
        return new Report(groups.getFirst(), groups.subList(1, groups.size()));
    }

    @GetMapping("/api/activity/usage/calls")
    Page calls(HttpServletRequest request, @RequestParam LocalDate from, @RequestParam LocalDate through,
               @RequestParam String zone, @RequestParam String entry, @RequestParam String provider,
               @RequestParam String model, @RequestParam(required = false) UUID work,
               @RequestParam(required = false) OffsetDateTime before, @RequestParam(required = false) UUID turn,
               @RequestParam(required = false) Integer sequence) {
        var scope = window(access.requireOwner(request), from, through, zone, entry);
        if (entry.isBlank() || (before == null) != (turn == null) || (before == null) != (sequence == null)
                || sequence != null && sequence < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用量明细的范围或分页位置无效");
        }
        ensureReady();
        var rows = usage.calls(scope, provider, model, work, before, turn, sequence, PAGE_SIZE + 1);
        return new Page(rows.stream().limit(PAGE_SIZE).toList(), rows.size() > PAGE_SIZE);
    }

    static Window window(String owner, LocalDate from, LocalDate through, String zone, String entry) {
        if (through.isBefore(from) || through.toEpochDay() - from.toEpochDay() >= 31
                || !Set.of("", "MAIN", "CHAT", "WORKER", "EXTERNAL").contains(entry)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择有效的入口和不超过 31 天的日期范围");
        }
        try {
            var id = ZoneId.of(zone);
            return new Window(owner, from.atStartOfDay(id).toOffsetDateTime(),
                    through.plusDays(1).atStartOfDay(id).toOffsetDateTime(), entry);
        } catch (DateTimeException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "日期或时区无效");
        }
    }

    private void ensureReady() {
        try {
            schema.ensureReady();
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "模型用量暂不可用");
        }
    }

    record Report(Group total, List<Group> groups) {}
    record Page(List<Call> calls, boolean more) {}
}
