package com.linkmind.conversation;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.stereotype.Component;

@Component
public class ConversationSchema {
    private final Flyway flyway;
    private volatile boolean ready;

    public ConversationSchema(DataSource dataSource) {
        flyway = Flyway.configure().dataSource(dataSource).load();
    }

    // Keep the existing health endpoint reachable when PostgreSQL is unavailable at startup.
    public synchronized void ensureReady() {
        if (!ready) {
            // 迁移成功才让后台领取任务。数据库暂时不可用时，下次请求可以重试。
            flyway.migrate();
            ready = true;
        }
    }

    public boolean isReady() {
        return ready;
    }
}
