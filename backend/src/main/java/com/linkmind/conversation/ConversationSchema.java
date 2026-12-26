package com.linkmind.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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
            flyway.migrate();
            afterMigration.forEach(Runnable::run);
            afterMigration.clear();
            ready = true;
        } finally {
            initialization.unlock();
        }
    }

    public boolean isReady() {
        return ready;
    }
}
