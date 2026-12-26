package com.linkmind.channel.im;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

import static com.linkmind.channel.im.ImService.*;

@RestController
@RequestMapping("/api/im")
record ImController(AccountAccess accounts, ImService im) {
    record Direct(String peer) {}
    record Favorite(Boolean favorite) {}

    @GetMapping("/state")
    State state(HttpServletRequest request) {
        return im.state(accounts.requireWorkspace(request));
    }

    @GetMapping("/people")
    List<Person> find(HttpServletRequest request, @RequestParam String q) {
        return im.find(accounts.requireWorkspace(request),q);
    }

    @PutMapping("/profile")
    Person profile(HttpServletRequest request, @RequestBody Profile input) {
        return im.profile(accounts.requireWorkspace(request),input);
    }

    @PostMapping("/contacts/{peer}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void contact(HttpServletRequest request, @PathVariable String peer, @RequestBody Relationship input) {
        im.contact(accounts.requireWorkspace(request),peer,input);
    }

    @PostMapping("/direct")
    Room direct(HttpServletRequest request, @RequestBody Direct input) {
        return im.direct(accounts.requireWorkspace(request),input.peer());
    }

    @PostMapping("/groups")
    Room group(HttpServletRequest request, @RequestBody Group input) {
        return im.group(accounts.requireWorkspace(request),input);
    }

    @GetMapping("/rooms/{room}/members")
    List<Member> members(HttpServletRequest request, @PathVariable String room) {
        return im.members(accounts.requireWorkspace(request),room);
    }

    @PostMapping("/rooms/{room}/group")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void update(HttpServletRequest request, @PathVariable String room, @RequestBody Update input) {
        im.update(accounts.requireWorkspace(request),room,input);
    }

    @PatchMapping("/rooms/{room}")
    Map<String,Long> preferences(HttpServletRequest request, @PathVariable String room, @RequestBody Preferences input) {
        return Map.of("draftVersion",im.preferences(accounts.requireWorkspace(request),room,input));
    }

    @GetMapping("/rooms/{room}/messages")
    List<Message> history(HttpServletRequest request, @PathVariable String room, @RequestParam(required=false) Long before,
                          @RequestParam(required=false) Long after, @RequestParam(defaultValue="") String q,
                          @RequestParam(defaultValue="50") int limit) {
        return im.history(accounts.requireWorkspace(request),room,before,after,q,limit);
    }

    @GetMapping("/messages/{id}")
    Message message(HttpServletRequest request, @PathVariable String id) {
        return im.message(accounts.requireWorkspace(request),id);
    }

    @GetMapping("/rooms/{room}/sent/{clientId}")
    List<Message> sent(HttpServletRequest request, @PathVariable String room, @PathVariable String clientId) {
        return im.sent(accounts.requireWorkspace(request),room,clientId);
    }

    @PostMapping("/rooms/{room}/messages")
    Message send(HttpServletRequest request, @PathVariable String room, @RequestBody Send input) {
        return im.send(accounts.requireWorkspace(request),room,input);
    }

    @PostMapping("/rooms/{room}/forward")
    List<Message> forward(HttpServletRequest request, @PathVariable String room, @RequestBody Forward input) {
        return im.forward(accounts.requireWorkspace(request),room,input);
    }

    @PostMapping("/messages/{id}/recall")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recall(HttpServletRequest request, @PathVariable String id) {
        im.recall(accounts.requireWorkspace(request),id);
    }

    @PutMapping("/messages/{id}/favorite")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void favorite(HttpServletRequest request, @PathVariable String id, @RequestBody Favorite input) {
        if (input.favorite==null) throw bad("请指定收藏状态");
        im.favorite(accounts.requireWorkspace(request),id,input.favorite);
    }

    @GetMapping("/favorites")
    List<Message> favorites(HttpServletRequest request, @RequestParam(required=false) String before,
                            @RequestParam(defaultValue="") String q, @RequestParam(defaultValue="50") int limit) {
        return im.search(accounts.requireWorkspace(request),true,before,q,limit);
    }

    @GetMapping("/search")
    List<Message> search(HttpServletRequest request, @RequestParam(required=false) String before,
                         @RequestParam String q, @RequestParam(defaultValue="50") int limit) {
        return im.search(accounts.requireWorkspace(request),false,before,q,limit);
    }
}
