package com.linkmind.conversation.assistant;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/assistant/profile")
class AssistantController {
    private final AccountAccess access;
    private final AssistantMapper db;

    AssistantController(AccountAccess access, AssistantMapper db) {
        this.access=access;
        this.db=db;
    }

    record Clear(long revision, String confirmation) {}

    @PostMapping("/{action:reset|delete}")
    @org.springframework.transaction.annotation.Transactional
    public void clear(HttpServletRequest request, @PathVariable String action, @RequestBody Clear input) {
        String owner=access.requireWorkspace(request);
        if (!"CLEAR_SHARED_MEMORY".equals(input.confirmation()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"需要确认清空共享长期记忆");
        var main=db.lockMain(owner);
        if (main.filter(db::busy).isPresent())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"请先结束助手当前对话和未完成的委托");
        boolean delete=action.equals("delete");
        db.save(owner,new AssistantProfile(input.revision(),"","","","",!delete,false))
                .orElseThrow(()->new ResponseStatusException(HttpStatus.CONFLICT,"助手设置已更新，请重新载入"));
        main.ifPresent(db::retire);
        if (delete) db.markDeleted(owner);
        db.clearMemory(owner);
    }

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
