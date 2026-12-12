package com.linkmind.memory.draft;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
@RequestMapping("/api/memory/draft-audiences")
record AudienceController(AccountAccess access, AudienceDirectory directory, ConversationSchema schema) {

    record Registration(String label) {}

    @PostMapping
    AudienceDirectory.Audience register(HttpServletRequest request, @RequestBody Registration input) {
        String owner = access.requireOwner(request);
        String label = input.label() == null ? "" : input.label().strip();
        if (label.isEmpty() || label.length() > 160 || label.chars().anyMatch(Character::isISOControl)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入有效的草稿受众名称");
        }
        schema.ensureReady();
        return directory.register(owner, UUID.randomUUID(), label)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "该受众已停用"));
    }
}
