package com.linkmind.conversation.assistant;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.turn.TurnJournal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
record EntryController(AccountAccess access, OriginMapper origins) {
    @GetMapping("/api/conversations/{id}/access")
    EntryCapabilities capabilities(HttpServletRequest request,@PathVariable UUID id,
                                   @RequestParam(required=false) UUID messageId) {
        return origins.capabilities(access.requireWorkspace(request),id,messageId).orElseThrow(TurnJournal::notFound);
    }
}
