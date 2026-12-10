package com.linkmind.local;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class LocalAccess {
    private static final String OWNER = LocalAccess.class.getName() + ".owner";

    private static final String LOCAL_OWNER = "local";
    private static final Set<String> LOOPBACK_ADDRESSES = Set.of(
            "127.0.0.1", "::1", "[::1]", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1");

    private final Map<String, String> passwords;
    private final boolean quickLogin;
    private final String origin;

    public LocalAccess(Environment environment,
                       @Value("${linkmind.local.origin}") String origin,
                       @Value("${linkmind.local.password}") String local,
                       @Value("${linkmind.local.quick-login}") String quickLoginMode,
                       @Value("${server.address}") String serverAddress,
                       @Value("${linkmind.replay.password-a}") String replayA,
                       @Value("${linkmind.replay.password-b}") String replayB) {
        this.origin = origin;
        boolean integration = environment.matchesProfiles("model-integration");
        if (integration || environment.matchesProfiles("replay")) {
            if (replayA.isBlank() || replayB.isBlank() || replayA.equals(replayB)) {
                throw new IllegalArgumentException("The replay profile requires two distinct replay passwords");
            }
            String namespace = environment.getProperty("LINKMIND_REPLAY_NAMESPACE", "").strip();
            String prefix = integration ? "model-check-" : "replay-";
            if (!namespace.isEmpty()) prefix += UUID.fromString(namespace) + "-";
            this.passwords = Map.of(prefix + "a", replayA, prefix + "b", replayB);
            this.quickLogin = false;
        } else {
            this.passwords = local.isBlank() ? Map.of() : Map.of(LOCAL_OWNER, local);
            boolean enabled = switch (quickLoginMode) {
                case "auto" -> local.isBlank();
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException("LINKMIND_LOCAL_QUICK_LOGIN must be auto, true or false");
            };
            this.quickLogin = enabled && LOOPBACK_ADDRESSES.contains(serverAddress)
                    && loopbackOrigin(origin);
        }
    }

    public Set<String> owners() {
        return quickLogin ? Set.of(LOCAL_OWNER) : passwords.keySet();
    }

    public void checkOrigin(HttpServletRequest request) {
        if (!origin.equals(request.getHeader("Origin"))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请求来源不受信任");
        }
    }

    boolean canQuickSignIn(HttpServletRequest request) {
        if (!quickLogin || !LOOPBACK_ADDRESSES.contains(request.getLocalAddr())
                || !LOOPBACK_ADDRESSES.contains(request.getRemoteAddr())) {
            return false;
        }
        // Vite appends the actual peer to this chain when forwarding requests.
        return Collections.list(request.getHeaders("X-Forwarded-For")).stream()
                .flatMap(header -> Arrays.stream(header.split(",", -1)))
                .map(String::strip)
                .allMatch(LOOPBACK_ADDRESSES::contains);
    }

    boolean hasPasswordLogin() {
        return !passwords.isEmpty();
    }

    String quickSignIn(HttpServletRequest request) {
        if (!canQuickSignIn(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "本机快捷入口未开启");
        }
        return startSession(request, LOCAL_OWNER);
    }

    public String signIn(HttpServletRequest request, String username, String password) {
        String expected = username == null ? null : passwords.get(username);
        if (passwords.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "请先设置 LINKMIND_LOCAL_PASSWORD");
        }
        if (expected == null || password == null || !MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), password.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "身份或密码有误");
        }
        return startSession(request, username);
    }

    private static String startSession(HttpServletRequest request, String owner) {
        HttpSession oldSession = request.getSession(false);
        if (oldSession != null) {
            oldSession.invalidate();
        }
        // 登录成功后换一份会话，后续请求凭新 Cookie 找回服务端保存的身份。
        request.getSession().setAttribute(OWNER, owner);
        return owner;
    }

    private static boolean loopbackOrigin(String origin) {
        URI uri = URI.create(origin);
        String host = uri.getHost();
        return host != null && ("localhost".equalsIgnoreCase(host) || LOOPBACK_ADDRESSES.contains(host))
                && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                && uri.getRawUserInfo() == null && uri.getRawPath().isEmpty()
                && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    public String requireOwner(HttpServletRequest request) {
        String owner = owner(request.getSession(false));
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录本机会话");
        }
        return owner;
    }

    public String owner(HttpSession session) {
        try {
            return session == null ? null : (String) session.getAttribute(OWNER);
        } catch (IllegalStateException expiredSession) {
            return null;
        }
    }
}
