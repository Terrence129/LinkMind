package com.linkmind.channel.im.agents;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

import static com.linkmind.channel.im.agents.Delegation.*;

@RestController
@RequestMapping("/api/im")
record AgentController(AccountAccess accounts, AgentRooms agents, AgentMapper db) {
    private UUID owner(HttpServletRequest request) {
        return UUID.fromString(accounts.requireWorkspace(request));
    }

    @GetMapping("/agents/attention")
    List<UUID> attention(HttpServletRequest request) {
        return db.attention(owner(request));
    }

    @GetMapping("/rooms/{room}/agents")
    AgentRooms.Snapshot snapshot(HttpServletRequest request,@PathVariable UUID room) {
        return agents.snapshot(owner(request),room);
    }

    @PutMapping("/rooms/{room}/agents")
    AgentRooms.Snapshot authorize(HttpServletRequest request,@PathVariable UUID room,@RequestBody AgentRooms.Access access) {
        return agents.authorize(owner(request),room,access);
    }

    @PostMapping("/rooms/{room}/tasks")
    Task submit(HttpServletRequest request,@PathVariable UUID room,@RequestBody Create create) {
        return agents.submit(owner(request),room,create);
    }

    @PostMapping("/rooms/{room}/tasks/{id}")
    Task change(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID id,@RequestBody Change change) {
        return agents.update(owner(request),room,id,change);
    }

    @GetMapping("/rooms/{room}/tasks/{id}/events")
    List<JsonNode> events(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID id,
                          @RequestParam(defaultValue="0") long after) {
        return agents.events(owner(request),room,id,after);
    }

    record Review(Boolean approve) {}

    @PostMapping("/rooms/{room}/agents/drafts/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void review(HttpServletRequest request,@PathVariable UUID room,@PathVariable UUID id,@RequestBody Review review) {
        require(review.approve()!=null,"请确认或放弃");
        agents.review(owner(request),room,id,review.approve());
    }
}
