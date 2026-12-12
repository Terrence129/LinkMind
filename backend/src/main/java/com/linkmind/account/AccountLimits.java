package com.linkmind.account;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

@Component
final class AccountLimits {
    private final Map<String, Integer> attempts = new HashMap<>();
    private long minute;

    synchronized void check(String address, String name, boolean registering) {
        long now = System.currentTimeMillis() / 60_000;
        if (minute != now) {
            attempts.clear();
            minute = now;
        }
        // Only trust the socket peer. The local Vite proxy is a shared source.
        count("ip/" + address, 60);
        if (registering) count("signup/" + address, 5);
        else count("user/" + name.toLowerCase(Locale.ROOT), 10);
    }

    private void count(String key, int limit) {
        if (attempts.merge(key, 1, Integer::sum) > limit) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "操作过于频繁，请稍等一分钟再试");
        }
    }
}
