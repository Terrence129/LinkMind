package com.linkmind.health;

import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    private final HealthMapper mapper;

    public HealthController(HealthMapper mapper) {
        this.mapper = mapper;
    }

    @GetMapping("/api/health")
    public ResponseEntity<HealthStatus> health() {
        boolean available;
        try {
            available = mapper.selectOne() == 1;
        } catch (DataAccessException exception) {
            available = false;
        }

        return ResponseEntity.status(available ? 200 : 503)
                .cacheControl(CacheControl.noStore())
                .body(new HealthStatus(available ? "up" : "down"));
    }

    public record HealthStatus(String status) {}
}
