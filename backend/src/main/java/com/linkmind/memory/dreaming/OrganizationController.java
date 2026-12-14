package com.linkmind.memory.dreaming;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@RestController
@RequestMapping("/api/memory/organization")
record OrganizationController(AccountAccess access,MemoryOrganizerMapper mapper,
                              @Value("${linkmind.memory.dreaming-enabled}") boolean enabled) {
    record Status(boolean enabled,MemoryOrganizerMapper.Coverage coverage,MemoryOrganizerMapper.Plan plan,
                  List<MemoryOrganizerMapper.Route> routes) {}
    record Schedule(UUID turn,int daily,int total) {}

    @GetMapping
    ResponseEntity<Status> status(HttpServletRequest request) {
        String owner=access.requireWorkspace(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                new Status(enabled,mapper.coverage(owner),mapper.plan(owner).orElse(null),mapper.routes(owner)));
    }

    @PostMapping
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void schedule(HttpServletRequest request,@RequestBody Schedule schedule) {
        String owner=access.requireWorkspace(request);
        if (!enabled || schedule.turn()==null || schedule.daily()<1 || schedule.daily()>20 ||
                schedule.total()<1 || schedule.total()>10000 ||
                mapper.schedule(owner,schedule.turn(),schedule.daily(),schedule.total())!=1)
            throw new ResponseStatusException(BAD_REQUEST,"请核对模型、每日上限和总条数");
    }

    @PostMapping("/pause")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void pause(HttpServletRequest request) {
        mapper.pause(access.requireWorkspace(request));
    }
}
