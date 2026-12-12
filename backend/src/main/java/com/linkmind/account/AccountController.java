package com.linkmind.account;

import com.linkmind.account.AccountAccess.Identity;
import com.linkmind.account.AccountAccess.Login;
import com.linkmind.conversation.ConversationSchema;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/session")
record AccountController(AccountAccess access, AccountMapper accounts, ConversationSchema schema, Passwords passwords,
                         AccountLimits limits, Optional<ReplayAccounts> replay) {
    private static final SecureRandom RANDOM = new SecureRandom();

    record Credentials(String username, String password) {
        @Override public String toString() { return "Credentials[redacted]"; }
    }
    record Change(String currentPassword, String newPassword) {
        @Override public String toString() { return "Change[redacted]"; }
    }
    record Recovery(String username, String code, String newPassword) {
        @Override public String toString() { return "Recovery[redacted]"; }
    }
    record Status(Boolean enabled) {}

    @GetMapping
    Identity current(HttpServletRequest request) {
        return access.require(request).identity();
    }

    @PostMapping("/register")
    @ResponseStatus(CREATED)
    Identity register(HttpServletRequest request, @RequestBody Credentials input) {
        realAccountsOnly();
        String name = username(input.username());
        limits.check(request.getRemoteAddr(), name, true);
        if (!name.matches("[a-zA-Z0-9_-]{3,32}")) {
            throw new ResponseStatusException(BAD_REQUEST, "用户名需要 3 至 32 个英文字母、数字、下划线或短横线");
        }
        if (Set.of("admin", "local").contains(name.toLowerCase(java.util.Locale.ROOT))) {
            throw new ResponseStatusException(CONFLICT, "这个用户名不可用，请换一个");
        }
        var user = accounts.register(name, passwords.encode(name, input.password()));
        if (user == null) throw new ResponseStatusException(CONFLICT, "这个用户名已被使用，请换一个或直接登录");
        return start(request, user);
    }

    @PostMapping
    Identity login(HttpServletRequest request, @RequestBody Credentials input) {
        String name = username(input.username());
        if (replay.isPresent()) {
            if (input.password() != null && replay.get().matches(name, input.password())) {
                return access.start(request, new Identity(name, name, "REPLAY"), 1);
            }
        } else {
            limits.check(request.getRemoteAddr(), name, false);
            schema.ensureReady();
            var user = accounts.find(name);
            if (passwords.matches(input.password(), user == null ? null : user.hash())) return start(request, user);
        }
        throw new ResponseStatusException(UNAUTHORIZED, "用户名或密码不正确");
    }

    private Identity start(HttpServletRequest request, AccountMapper.Credentials user) {
        return access.start(request, new Identity(user.owner(), user.username(), user.role()), user.version());
    }

    @PostMapping("/logout")
    @ResponseStatus(NO_CONTENT)
    void logout(HttpServletRequest request) {
        request.getSession(false).invalidate();
    }

    @PostMapping("/password")
    @ResponseStatus(NO_CONTENT)
    void changePassword(HttpServletRequest request, @RequestBody Change input) {
        Login login = verify(request, input.currentPassword());
        String hash = passwords.encode(login.identity().username(), input.newPassword());
        if (accounts.change(login.identity().owner(), login.version(), hash) != 1) throw stale();
        access.start(request, login.identity(), login.version() + 1);
    }

    @PostMapping("/recovery-code")
    Map<String, String> recoveryCode(HttpServletRequest request, @RequestBody Change input) {
        Login login = verify(request, input.currentPassword());
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        String code = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        if (accounts.saveRecovery(login.identity().owner(), login.version(), digest(code)) != 1) throw stale();
        return Map.of("code", code);
    }

    @PostMapping("/recover")
    @ResponseStatus(NO_CONTENT)
    void recover(HttpServletRequest request, @RequestBody Recovery input) {
        realAccountsOnly();
        String name = username(input.username());
        limits.check(request.getRemoteAddr(), name, false);
        String code = input.code() == null ? "" : input.code().strip();
        if (code.length() != 32 || accounts.recover(name, digest(code), passwords.encode(name, input.newPassword())) != 1) {
            throw new ResponseStatusException(BAD_REQUEST, "用户名或恢复码不正确，也可能已使用过");
        }
    }

    @GetMapping("/users")
    List<AccountMapper.Member> members(HttpServletRequest request) {
        access.requireAdmin(request);
        return accounts.members();
    }

    @PutMapping("/users/{id}")
    @ResponseStatus(NO_CONTENT)
    void setEnabled(HttpServletRequest request, @PathVariable UUID id, @RequestBody Status status) {
        access.requireAdmin(request);
        if (status.enabled() == null) throw new ResponseStatusException(BAD_REQUEST, "请指定账号状态");
        if (accounts.setEnabled(id.toString(), status.enabled()) != 1) throw new ResponseStatusException(CONFLICT, "账号状态已变化，请刷新");
    }

    private Login verify(HttpServletRequest request, String password) {
        realAccountsOnly();
        Login login = access.require(request);
        String name = login.identity().username();
        limits.check(request.getRemoteAddr(), name, false);
        var user = accounts.find(name);
        if (user == null || user.version() != login.version()) throw stale();
        if (!passwords.matches(password, user.hash())) throw new ResponseStatusException(BAD_REQUEST, "当前密码不正确");
        return login;
    }

    private void realAccountsOnly() {
        if (replay.isPresent()) throw new ResponseStatusException(FORBIDDEN, "回放环境不支持账号管理");
        schema.ensureReady();
    }

    private static ResponseStatusException stale() {
        return new ResponseStatusException(UNAUTHORIZED, "账号状态已变化，请重新登录");
    }

    private static String username(String value) {
        if (value == null || value.isBlank() || value.length() > 80) throw new ResponseStatusException(BAD_REQUEST, "请检查用户名");
        return value.strip();
    }

    private static String digest(String code) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(code.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
