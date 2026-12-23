package com.linkmind.conversation.assistant;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.conversation.work.WorkAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
@RequestMapping("/api/assistant/profile")
class AssistantController {
    private final AccountAccess access;
    private final AssistantMapper db;
    private final OriginMapper origins;
    private final WorkAccess works;
    private final NoticeMapper notices;
    private final TurnJournal journal;

    AssistantController(AccountAccess access, AssistantMapper db, OriginMapper origins, WorkAccess works,
                        NoticeMapper notices, TurnJournal journal) {
        this.access=access;
        this.db=db;
        this.origins=origins;
        this.works=works;
        this.notices=notices;
        this.journal=journal;
    }

    record Clear(Long revision, String confirmation) {}
    record Change(Long revision) {}

    @PostMapping("/{action:reset|delete}")
    @Transactional
    public void clear(HttpServletRequest request, @PathVariable String action, @RequestBody Clear input) {
        String owner=access.requireWorkspace(request);
        if (input.revision()==null || input.revision()<0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"缺少有效的助手版本");
        if (!"CLEAR_SHARED_MEMORY".equals(input.confirmation()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"需要确认清空共享长期记忆");
        origins.lock(owner);
        var main=origins.lockMain(owner);
        if (main.filter(db::busy).isPresent())
            throw new ResponseStatusException(HttpStatus.CONFLICT,"请先结束助手当前对话和未完成的委托");
        db.change(owner,input.revision(),action,true).orElseThrow(AssistantController::conflict);
        stop(owner);
        main.ifPresent(id -> {
            works.retire(owner,id);
            db.retire(id);
        });
        db.clearMemory(owner);
    }

    @PostMapping("/{action:pause|resume|recreate}")
    @Transactional
    public AssistantProfile change(HttpServletRequest request, @PathVariable String action, @RequestBody Change input) {
        String owner=access.requireWorkspace(request);
        if (input.revision()==null || input.revision()<0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"缺少有效的助手版本");
        origins.lock(owner);
        var main=origins.lockMain(owner);
        var profile=db.change(owner,input.revision(),action,false).orElseThrow(AssistantController::conflict);
        if (profile.paused()) {
            main.ifPresent(this::cancel);
            stop(owner);
            works.suspend(owner);
        } else if (action.equals("resume")) {
            works.renew(owner,profile.generation());
        }
        return profile;
    }

    private void stop(String owner) {
        db.executing(owner).forEach(this::cancel);
        notices.cancelPending(owner);
        db.stopPending(owner);
    }

    private void cancel(UUID id) {
        for (UUID turn : works.liveTurns(id))
            journal.cancelLocked(journal.mapper().findScopedTurn(id,turn).orElseThrow(),null,"ASSISTANT_PAUSED");
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"助手状态已更新，请重新载入");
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
        return db.save(owner, input.checked(current)).orElseThrow(AssistantController::conflict);
    }
}
