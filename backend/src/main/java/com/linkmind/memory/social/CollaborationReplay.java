package com.linkmind.memory.social;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** Stand-in for an authenticated channel adapter; available only in the isolated synthetic-account test profiles. */
@RestController
@Profile({"replay","model-integration"})
@RequestMapping("/api/replay/memory/social")
record CollaborationReplay(AccountAccess access, CollaborationSources sources,
                           GroupConversation groups) {

    @PostMapping("/feeds")
    CollaborationSources.Registration register(HttpServletRequest request,@RequestBody CollaborationSources.Feed feed) {
        return sources.register(access.requireWorkspace(request),feed);
    }

    @PostMapping("/feeds/{feed}/events")
    CollaborationSources.Receipt event(HttpServletRequest request,@PathVariable UUID feed,@RequestBody CollaborationSources.Event event) {
        return sources.observe(access.requireWorkspace(request),feed,event);
    }

    @PostMapping("/feeds/{feed}/events/{source}/reply")
    GroupConversation.Reply reply(HttpServletRequest request,@PathVariable UUID feed,@PathVariable UUID source) {
        return groups.answer(access.requireWorkspace(request),feed,source);
    }

    @PostMapping("/feeds/{feed}/revoke")
    void revoke(HttpServletRequest request,@PathVariable UUID feed) { sources.revoke(access.requireWorkspace(request),feed); }

    record Pair(UUID first,UUID second,String name) {}

    @PostMapping("/identities")
    Map<String,UUID> link(HttpServletRequest request,@RequestBody Pair pair) {
        return Map.of("personId",sources.link(access.requireWorkspace(request),pair.first(),pair.second(),pair.name()));
    }

    @PostMapping("/identities/{actor}/unlink")
    void unlink(HttpServletRequest request,@PathVariable UUID actor) { sources.unlink(access.requireWorkspace(request),actor); }
}
