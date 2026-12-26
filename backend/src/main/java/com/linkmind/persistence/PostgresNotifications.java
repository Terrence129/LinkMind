package com.linkmind.persistence;

import org.postgresql.PGConnection;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Lazy;

import java.sql.SQLException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** LISTEN is session-scoped. This connection must never be returned to the request pool. */
@Component
@Lazy
public final class PostgresNotifications {
    private final PGSimpleDataSource source = new PGSimpleDataSource();

    PostgresNotifications(@Value("${spring.datasource.url}") String url,
                          @Value("${spring.datasource.username}") String user,
                          @Value("${spring.datasource.password:}") String password) {
        source.setUrl(url);
        source.setUser(user);
        source.setPassword(password);
        source.setApplicationName("linkmind-im-events");
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
    }

    public void subscribe(BooleanSupplier needed, Runnable connected, Consumer<String> changed)
            throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("LISTEN linkmind_im");
            // Resynchronise after LISTEN commits, including on reconnect after a database restart.
            connected.run();
            var pg = connection.unwrap(PGConnection.class);
            while (needed.getAsBoolean()) {
                var events = pg.getNotifications(5000);
                if (events == null || events.length == 0) {
                    if (!connection.isValid(3)) throw new SQLException("Notification connection lost");
                    continue;
                }
                for (var event : events) changed.accept(event.getParameter());
            }
        }
    }
}
