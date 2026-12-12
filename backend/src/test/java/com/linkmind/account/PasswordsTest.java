package com.linkmind.account;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class PasswordsTest {
    @Test void verifiesNormalizedPassphrasesWithIndependentSalts() {
        var passwords = new Passwords();
        String value = "café 与我的第一个私人助手会话";
        String hash = passwords.encode("demo", value);
        assertNotEquals(hash, passwords.encode("demo", value));
        assertTrue(passwords.matches(value.replace("é", "e\u0301"), hash));
        assertFalse(passwords.matches(value, null));
        assertFalse(passwords.matches(value + " ", hash));
        assertThrows(ResponseStatusException.class, () -> passwords.encode("demo", "too short"));
        assertThrows(ResponseStatusException.class, () -> passwords.encode("demo", "a".repeat(129)));
        assertThrows(ResponseStatusException.class, () -> passwords.encode("demo", "123456789012345"));
    }
}
