package com.linkmind.account;

import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** A replay process can see only its own two synthetic identities. */
@Component
@Profile({"replay", "model-integration"})
final class ReplayAccounts {
    private final Map<String, String> credentials;

    ReplayAccounts(Environment env) {
        String a = env.getRequiredProperty("linkmind.replay.password-a");
        String b = env.getRequiredProperty("linkmind.replay.password-b");
        if (a.isBlank() || b.isBlank() || a.equals(b)) {
            throw new IllegalArgumentException("The replay profile requires two distinct replay passwords");
        }
        String prefix = env.matchesProfiles("model-integration") ? "model-check-" : "replay-";
        String namespace = env.getProperty("LINKMIND_REPLAY_NAMESPACE", "").strip();
        if (!namespace.isEmpty()) prefix += UUID.fromString(namespace) + "-";
        credentials = Map.of(prefix + "a", a, prefix + "b", b);
    }

    Set<String> owners() { return credentials.keySet(); }

    boolean matches(String name, String password) {
        String expected = credentials.get(name);
        return expected != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                password.getBytes(StandardCharsets.UTF_8));
    }
}
