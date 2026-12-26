package com.linkmind.persistence;

import com.linkmind.LinkMindApplication;
import com.linkmind.conversation.ConversationMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MyBatisBoundaryTest {
    @Test
    void mapperArgumentsKeepTheirNames() {
        for (var method : ConversationMapper.class.getDeclaredMethods()) {
            for (var parameter : method.getParameters()) {
                assertTrue(parameter.isNamePresent(), "Compile with -parameters for MyBatis: " + method);
            }
        }
    }

    @Test
    void businessClassesUseMappersForDatabaseAccess() throws Exception {
        var classes = Path.of(LinkMindApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var violations = new ArrayList<String>();
        try (var files = Files.walk(classes.resolve("com/linkmind"))) {
            for (var file : files.filter(path -> path.toString().endsWith(".class")).sorted().toList()) {
                Path name = classes.relativize(file);
                // JVM class names and method descriptors record fully qualified references, including inferred types.
                String bytecode = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                // LISTEN is session transport only. No business reads or writes belong in this class.
                boolean listener = name.equals(Path.of("com/linkmind/persistence/PostgresNotifications.class"));
                boolean typeHandler = name.equals(Path.of("com/linkmind/persistence/PostgresUuidTypeHandler.class"));
                boolean dataSourceConfiguration = name.equals(Path.of("com/linkmind/persistence/MyBatisConfiguration.class"))
                        || name.equals(Path.of("com/linkmind/conversation/ConversationSchema.class"));
                if (bytecode.contains("org/springframework/jdbc/")
                        || (!typeHandler && !listener && bytecode.contains("java/sql/"))
                        || (!dataSourceConfiguration && bytecode.contains("javax/sql/"))) {
                    violations.add(name.toString());
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "Use a MyBatis mapper for business SQL: " + violations);
    }
}
