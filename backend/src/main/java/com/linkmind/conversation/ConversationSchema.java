package com.linkmind.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.exception.FlywayValidateException;
import org.springframework.stereotype.Component;

@Component
public class ConversationSchema {
    private final Flyway flyway;
    private final List<Runnable> afterMigration = new ArrayList<>();
    // A monitor held over JDBC pins a virtual thread to its carrier on Java 21. Allow
    // concurrent first requests to park while a single caller migrates and runs callbacks.
    private final ReentrantLock initialization = new ReentrantLock();
    private volatile boolean ready;

    public ConversationSchema(DataSource dataSource) {
        flyway = Flyway.configure().dataSource(dataSource).load();
    }

    // Register at construction. A failed initialization keeps readers and jobs out until retry.
    public void beforeReady(Runnable action) {
        initialization.lock();
        try {
            if (ready) action.run();
            else afterMigration.add(action);
        } finally {
            initialization.unlock();
        }
    }

    // Keep the existing health endpoint reachable when PostgreSQL is unavailable at startup.
    public void ensureReady() {
        if (ready) return;
        initialization.lock();
        try {
            if (ready) return;
            // 迁移成功才让后台领取任务。数据库暂时不可用时，下次请求可以重试。
            migrate();
            afterMigration.forEach(Runnable::run);
            afterMigration.clear();
            ready = true;
        } finally {
            initialization.unlock();
        }
    }

    private void migrate() {
        try {
            flyway.migrate();
        } catch (FlywayValidateException failure) {
            // The IM-only preview shipped V170+ before the calendar series was
            // present. Only that gap can be filled out of order. Flyway still
            // verifies the checksums of every applied migration before writing.
            var info=flyway.info();
            var current=info.current();
            if (current==null || current.getVersion()==null
                    || current.getVersion().compareTo(MigrationVersion.fromVersion("170"))<0
                    || current.getVersion().compareTo(MigrationVersion.fromVersion("182"))>0) throw failure;
            var calendar=Set.of("136","137","138","139","140","141");
            boolean missing=false;
            for (var migration:info.all()) {
                if (migration.getState()!=MigrationState.IGNORED) continue;
                if (migration.getVersion()==null || !calendar.contains(migration.getVersion().getVersion())) throw failure;
                missing=true;
            }
            if (!missing) throw failure;
            Flyway.configure().configuration(flyway.getConfiguration()).outOfOrder(true).load().migrate();
        }
    }

    public boolean isReady() {
        return ready;
    }
}
