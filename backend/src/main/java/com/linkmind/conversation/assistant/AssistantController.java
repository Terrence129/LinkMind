package com.linkmind.conversation.assistant;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/assistant/profile")
record AssistantController(AccountAccess access, AssistantMapper db) {
    @GetMapping
    AssistantProfile profile(HttpServletRequest request) {
        String owner = access.requireWorkspace(request);
        return db.profile(owner).orElse(AssistantProfile.EMPTY);
    }

    @PostMapping
    AssistantProfile save(HttpServletRequest request, @RequestBody AssistantProfile input) {
        String owner = access.requireWorkspace(request);
        var current = db.profile(owner).orElse(AssistantProfile.EMPTY);
        return db.save(owner, input.checked(current)).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "助手设置已在其他页面更新，请重新载入"));
    }
}
