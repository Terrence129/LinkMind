package com.linkmind.memory.social;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.local.LocalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

/** Stand-in for an authenticated channel adapter; available only in the isolated synthetic-account test profiles. */
@RestController
@Profile({"replay","model-integration"})
@RequestMapping("/api/replay/memory/social")
class CollaborationReplay {
    private final LocalAccess access;
    private final CollaborationSources sources;
    private final ConversationSchema schema;
    private final GroupConversation groups;

    CollaborationReplay(LocalAccess access, CollaborationSources sources, ConversationSchema schema, GroupConversation groups) {
        this.access=access;
        this.sources=sources;
        this.schema=schema;
        this.groups=groups;
    }

    @PostMapping("/feeds")
    CollaborationSources.Registration register(HttpServletRequest request,@RequestBody CollaborationSources.Feed feed) {
        return sources.register(owner(request),feed);
    }

    @PostMapping("/feeds/{feed}/events")
    CollaborationSources.Receipt event(HttpServletRequest request,@PathVariable UUID feed,@RequestBody CollaborationSources.Event event) {
        return sources.observe(owner(request),feed,event);
    }

    @PostMapping("/feeds/{feed}/events/{source}/reply")
    GroupConversation.Reply reply(HttpServletRequest request,@PathVariable UUID feed,@PathVariable UUID source) {
        return groups.answer(owner(request),feed,source);
    }

    @PostMapping("/feeds/{feed}/revoke")
    void revoke(HttpServletRequest request,@PathVariable UUID feed) { sources.revoke(owner(request),feed); }

    record Pair(UUID first,UUID second,String name) {}

    @PostMapping("/identities")
    Map<String,UUID> link(HttpServletRequest request,@RequestBody Pair pair) {
        return Map.of("personId",sources.link(owner(request),pair.first(),pair.second(),pair.name()));
    }

    @PostMapping("/identities/{actor}/unlink")
    void unlink(HttpServletRequest request,@PathVariable UUID actor) { sources.unlink(owner(request),actor); }

    private String owner(HttpServletRequest request) {
        access.checkOrigin(request);
        String owner=access.requireOwner(request);
        schema.ensureReady();
        return owner;
    }
}
