package com.linkmind.conversation.work;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
record WorkScheduleController(AccountAccess access, WorkService work) {
    @PostMapping("/api/work/{id}/schedule")
    WorkView change(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkSchedule.Change change) {
        String owner = access.requireWorkspace(request);
        return work.changeSchedule(owner, id, change);
    }
}
