package com.linkmind.channel;

import com.linkmind.channel.archive.ArchiveMapper;
import com.linkmind.local.LocalAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

@RestController
final class ChannelSources {
    private final ArchiveMapper archive;
    private final LocalAccess access;
    private final ObjectMapper json;

    ChannelSources(ArchiveMapper archive, LocalAccess access, ObjectMapper json) {
        this.archive=archive;
        this.access=access;
        this.json=json;
    }

    @GetMapping("/api/channel/sources/{id}")
    JsonNode sources(HttpServletRequest request, @PathVariable UUID id) {
        String owner=access.requireOwner(request);
        return archive.source(owner,id).map(json::readTree)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.GONE,"这次查询的出处已失效"));
    }
}
