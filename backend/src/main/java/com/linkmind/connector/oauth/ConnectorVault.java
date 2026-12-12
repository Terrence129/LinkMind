package com.linkmind.connector.oauth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/** Keep credentials off the model, logs and DB plaintext. Bind each value to its owner and purpose. */
@Component
public final class ConnectorVault {
    private final SecureRandom random = new SecureRandom();
    private final String configured;
    private final Path file;
    private SecretKeySpec key;

    public ConnectorVault(@Value("${LINKMIND_CONNECTOR_KEY:}") String configured,
                          @Value("${LINKMIND_CONNECTOR_KEY_FILE:${user.home}/Library/Application Support/LinkMind/connectors.key}") String path) {
        this.configured = configured;
        this.file = Path.of(path).toAbsolutePath();
    }

    private synchronized SecretKeySpec key() throws IOException {
        if (key != null) return key;
        byte[] bytes;
        if (!configured.isBlank()) {
            bytes = Base64.getDecoder().decode(configured.strip());
        } else {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(file.getParent());
                Path temp = Files.createTempFile(file.getParent(), ".connectors-", ".key",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    byte[] generated = new byte[32];
                    random.nextBytes(generated);
                    Files.write(temp, generated);
                    Files.createLink(file, temp);
                } catch (FileAlreadyExistsException concurrent) {
                    // Another instance published its complete key first.
                } finally {
                    Files.deleteIfExists(temp);
                }
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || !PosixFilePermissions.fromString("rw-------").containsAll(Files.getPosixFilePermissions(file)))
                throw new IOException("Unsafe key file");
            bytes = Files.readAllBytes(file);
        }
        if (bytes.length != 32) throw new IOException("Expected a 256-bit connector key");
        return key = new SecretKeySpec(bytes, "AES");
    }

    public String seal(String context, String value) {
        return transform(context, value, true);
    }

    public String open(String context, String value) {
        return transform(context, value, false);
    }

    private String transform(String context, String value, boolean encrypt) {
        try {
            byte[] nonce = new byte[12];
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] message;
            if (encrypt) {
                random.nextBytes(nonce);
                message = value.getBytes(StandardCharsets.UTF_8);
            } else {
                var input = ByteBuffer.wrap(Base64.getDecoder().decode(value));
                if (input.remaining() < 28) throw new IOException();
                input.get(nonce);
                message = new byte[input.remaining()];
                input.get(message);
            }
            cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(context.getBytes(StandardCharsets.UTF_8));
            var result = cipher.doFinal(message);
            return encrypt ? Base64.getEncoder().encodeToString(ByteBuffer.allocate(12 + result.length).put(nonce).put(result).array())
                    : new String(result, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IOException | IllegalArgumentException failure) {
            throw new IllegalStateException("连接凭据不可用，请检查本机密钥配置");
        }
    }
}
