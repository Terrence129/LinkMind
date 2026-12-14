package com.linkmind.channel;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.ExplorationMapper.Preference;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Set;

@RestController
@RequestMapping("/api/memory/exploration")
record ExplorationController(AccountAccess access,ExplorationMapper visits) {
    record View(Preference preference, ExplorationMapper.Usage usage) {}

    @GetMapping
    View view(HttpServletRequest request) {
        String owner=access.requireWorkspace(request);
        return new View(visits.preference(owner).orElse(new Preference(0,"ASK",null,0,BigDecimal.ZERO,false)),visits.usage(owner));
    }

    @PostMapping
    View change(HttpServletRequest request,@RequestBody Preference p) {
        String owner=access.requireWorkspace(request);
        if (p.mode()==null || !Set.of("ASK","INTERACTION","IDLE").contains(p.mode())
                || p.dailyLimit()<0 || p.dailyLimit()>24 || p.dailyUsd()==null || p.dailyUsd().signum()<0
                || p.dailyUsd().compareTo(BigDecimal.TEN)>0 || p.dailyUsd().scale()>4
                || (!"ASK".equals(p.mode()) && (p.dailyLimit()==0 || p.dailyUsd().signum()==0)))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"自动探索需要设置每日次数和费用上限");
        if (visits.save(owner,p)!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"探索偏好已变化，请刷新后核对");
        return view(request);
    }
}
