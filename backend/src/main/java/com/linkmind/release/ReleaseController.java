package com.linkmind.release;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequestMapping("/api/releases")
public record ReleaseController(AccountAccess access, ConversationSchema schema, ReleaseCatalog catalog,
                                ReleaseMapper mapper, ReleaseAccess permissions) {
    record Index(List<ReleaseCatalog.Header> versions, List<ReleaseMapper.Reading> readings, boolean engineering) {}
    record Product(ReleaseCatalog.Header header, String body) {}

    @GetMapping
    Index index(HttpServletRequest request) {
        String owner = access.requireOwner(request);
        schema.ensureReady();
        return new Index(catalog.published.stream().map(ReleaseCatalog.Release::header).toList(),
                mapper.readings(owner), permissions.creator(owner));
    }

    @GetMapping("/{version}")
    Product product(HttpServletRequest request, @PathVariable String version) {
        access.requireOwner(request);
        var release = require(version);
        return new Product(release.header(), release.body());
    }

    @GetMapping("/{version}/engineering")
    List<ReleaseCatalog.Chapter> engineering(HttpServletRequest request, @PathVariable String version) {
        if (!permissions.creator(access.requireOwner(request))) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return require(version).chapters();
    }

    @PostMapping("/{version}/introduction")
    boolean introduce(HttpServletRequest request, @PathVariable String version) {
        String owner = access.requireOwner(request);
        var current = catalog.published.getFirst().header();
        schema.ensureReady();
        return current.announce() && current.version().equals(version)
                && mapper.claimIntroduction(owner, version) == 1;
    }

    @PutMapping("/{version}/{action:read|dismiss}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void mark(HttpServletRequest request, @PathVariable String version, @PathVariable String action) {
        String owner = access.requireOwner(request);
        String id = require(version).header().version();
        schema.ensureReady();
        mapper.mark(owner, id, "read".equals(action));
    }

    private ReleaseCatalog.Release require(String version) {
        return catalog.find(version).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
