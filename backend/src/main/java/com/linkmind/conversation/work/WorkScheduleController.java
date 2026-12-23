package com.linkmind.conversation.work;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
record WorkScheduleController(AccountAccess access, WorkService work) {
    @GetMapping("/api/activity/work")
    java.util.List<WorkView> activity(HttpServletRequest request,@RequestParam(defaultValue="false") boolean openOnly,
                                     @RequestParam(defaultValue="false") boolean pendingOnly) {
        return work.workItems(access.requireWorkspace(request),null,openOnly,pendingOnly);
    }

    @PostMapping("/api/work/{id}/schedule")
    WorkView change(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkSchedule.Change change) {
        String owner = access.requireWorkspace(request);
        return work.changeSchedule(owner, id, change);
    }
}
