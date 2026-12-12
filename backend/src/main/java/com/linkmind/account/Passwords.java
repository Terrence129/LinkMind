package com.linkmind.account;

import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

@Component
final class Passwords {
    private static final String ALGORITHM = "pbkdf2-sha256-600k";
    private final PasswordEncoder encoder = new DelegatingPasswordEncoder(ALGORITHM, Map.of(ALGORITHM,
            new Pbkdf2PasswordEncoder("", 16, 600_000,
                    Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256)));
    private final String dummy = encoder.encode(UUID.randomUUID().toString());

    String encode(String username, String password) {
        String value = normalize(password);
        int length = value.codePointCount(0, value.length());
        if (length < 15 || length > 128 || value.isBlank()) {
            throw new ResponseStatusException(BAD_REQUEST, "密码需要 15 至 128 个字符，可以用一句好记的话");
        }
        String lower = value.strip().toLowerCase(Locale.ROOT);
        if (lower.equals(username.toLowerCase(Locale.ROOT)) || lower.codePoints().distinct().count() < 2
                || Set.of("123456789012345", "1234567890123456", "password12345678", "qwertyuiopasdfgh").contains(lower)) {
            throw new ResponseStatusException(BAD_REQUEST, "这个密码太容易猜到，请换一个");
        }
        return encoder.encode(value);
    }

    boolean matches(String password, String hash) {
        // Unknown and disabled accounts pay the same verification cost.
        return encoder.matches(normalize(password), hash == null ? dummy : hash) && hash != null;
    }

    private String normalize(String password) {
        if (password == null || password.length() > 256) throw new ResponseStatusException(BAD_REQUEST, "请检查密码长度");
        return Normalizer.normalize(password, Normalizer.Form.NFC);
    }
}
