package com.linkmind.account;

import com.linkmind.conversation.ConversationSchema;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
public final class AccountAccess {
    private static final String KEY = AccountAccess.class.getName();
    private static final long LIFETIME = Duration.ofDays(7).toMillis();

    record Identity(String owner, String username, String role) {}
    record Login(Identity identity, long version) {}
    private final AccountMapper accounts;
    private final ConversationSchema schema;
    private final ReplayAccounts replay;

    AccountAccess(AccountMapper accounts, ConversationSchema schema, Optional<ReplayAccounts> replay) {
        this.accounts = accounts;
        this.schema = schema;
        this.replay = replay.orElse(null);
    }

    public Set<String> owners() {
        if (replay != null) return replay.owners();
        return installed() ? accounts.owners() : Set.of();
    }

    public boolean active(String owner) {
        if (owner.isBlank()) return false;
        if (replay != null) return replay.owners().contains(owner);
        UUID id;
        try { id = UUID.fromString(owner); }
        catch (IllegalArgumentException invalid) { return false; }
        return id.toString().equals(owner) && installed() && accounts.active(id);
    }

    // Configured channels and scheduled work can wake up before the first HTTP request.
    private boolean installed() {
        return schema.isReady() || accounts.installed();
    }

    Identity start(HttpServletRequest request, Identity identity, long version) {
        HttpSession previous = request.getSession(false);
        if (previous != null) previous.invalidate();
        request.getSession().setAttribute(KEY, new Login(identity, version));
        return identity;
    }

    private Login current(HttpSession session) {
        if (session == null) return null;
        try {
            if (!(session.getAttribute(KEY) instanceof Login login)) return null;
            Identity identity = login.identity();
            if (System.currentTimeMillis() - session.getCreationTime() < LIFETIME
                    && (replay == null ? accounts.current(identity.owner(), login.version(), identity.role())
                                       : replay.owners().contains(identity.owner()))) {
                return login;
            }
            session.invalidate();
        } catch (IllegalStateException expired) {
            // Another request may log out while a stream is still open.
        }
        return null;
    }

    public String owner(HttpSession session) {
        Login login = current(session);
        return login == null ? null : login.identity().owner();
    }

    Login require(HttpServletRequest request) {
        if (request.getAttribute(KEY) instanceof Login login) return login;
        Login login = current(request.getSession(false));
        if (login == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请重新登录");
        // A tab left open across account switches must never write into the other workspace.
        String expected = request.getHeader("X-LinkMind-Owner");
        if (expected != null && !expected.equals(login.identity().owner())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "登录账号已切换，请刷新页面");
        }
        request.setAttribute(KEY, login);
        return login;
    }

    public String requireOwner(HttpServletRequest request) {
        return require(request).identity().owner();
    }

    void requireAdmin(HttpServletRequest request) {
        if (!"ADMIN".equals(require(request).identity().role())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可以管理用户");
        }
    }

    public String requireWorkspace(HttpServletRequest request) {
        return requireWorkspace(request, "会话存储暂不可用");
    }

    public String requireWorkspace(HttpServletRequest request, String unavailable) {
        String owner = requireOwner(request);
        try {
            schema.ensureReady();
        } catch (RuntimeException failure) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, unavailable, failure);
        }
        return owner;
    }
}
