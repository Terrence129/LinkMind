package com.linkmind.memory.social;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/memory/identities")
record IdentityController(AccountAccess access, CollaborationSources sources, CollaborationSourcesMapper mapper) {
    record Actor(UUID id,String application,String name,String matter,String account,String confirmedName,String basis,String linkedName) {}

    @GetMapping
    ResponseEntity<List<Actor>> actors(HttpServletRequest request,@RequestParam(defaultValue="") String query,
                                      @RequestParam(required=false) UUID after) {
        String owner=access.requireWorkspace(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(mapper.actors(owner,query.strip(),after));
    }

    record Pair(UUID first,UUID second,String name) {}

    @PostMapping
    Map<String,UUID> link(HttpServletRequest request,@RequestBody Pair pair) {
        return Map.of("personId",sources.link(access.requireWorkspace(request),pair.first(),pair.second(),pair.name()));
    }

    @PostMapping("/{actor}/unlink")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void unlink(HttpServletRequest request,@PathVariable UUID actor) { sources.unlink(access.requireWorkspace(request),actor); }
}
