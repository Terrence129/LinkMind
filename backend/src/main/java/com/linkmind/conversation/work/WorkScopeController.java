package com.linkmind.conversation.work;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

@RestController
@RequestMapping("/api/conversations/{id}/observations")
record WorkScopeController(AccountAccess access, WorkObservations observations) {
    record Confirmation(UUID operationId, String confirmation, UUID workId, Long version, JsonNode spec) {}

    @GetMapping
    WorkObservations.Overview list(HttpServletRequest request, HttpServletResponse response, @PathVariable UUID id) {
        response.setHeader("Cache-Control", "no-store");
        return observations.list(access.requireWorkspace(request), id);
    }

    @PostMapping
    WorkObservations.Active confirm(HttpServletRequest request, HttpServletResponse response, @PathVariable UUID id,
                                    @RequestBody Confirmation action) {
        response.setHeader("Cache-Control", "no-store");
        return observations.confirm(access.requireWorkspace(request), id, action);
    }
}
