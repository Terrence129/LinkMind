package com.linkmind.channel;

import com.linkmind.account.AccountAccess;
import com.linkmind.conversation.ConversationSchema;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/** A question remains in Activity even when no paired, reachable recipient exists. */
@Service
public class OwnerContact {
    private final Routes routes;
    private final ChannelMapper channel;
    private final ConversationSchema schema;
    private final AccountAccess accounts;
    private final ObjectProvider<ChannelEndpoint> endpoints;
    private final ConcurrentHashMap<String,Instant> foreground = new ConcurrentHashMap<>();

    OwnerContact(Routes routes,ChannelMapper channel,ConversationSchema schema,AccountAccess accounts,
                 ObjectProvider<ChannelEndpoint> endpoints) {
        this.routes=routes;
        this.channel=channel;
        this.schema=schema;
        this.accounts=accounts;
        this.endpoints=endpoints;
    }

    /** Two missed foreground polls expire this hint. It conveys neither authority nor a read receipt. */
    public void activeWeb(String owner) {
        foreground.put(owner, Instant.now().plusSeconds(12));
    }

    @Scheduled(fixedDelay=2000)
    void route() {
        if (!schema.isReady()) return;
        var now=Instant.now();
        foreground.values().removeIf(until -> !until.isAfter(now));
        var candidates=routes.pending();
        if (candidates.isEmpty()) return;
        var channels=endpoints.stream().collect(Collectors.toMap(ChannelEndpoint::application,e->e));
        var reachable=new java.util.HashMap<UUID,Boolean>();
        var chosen=new HashSet<UUID>();
        for (var r:candidates) {
            if (chosen.contains(r.turn()) || (foreground.containsKey(r.owner()) && !"PREFERRED".equals(r.reason()))) continue;
            // LISTENING proves transport readiness only. The owner's last verified DM orders reachable routes.
            if (r.source()!=null && !reachable.computeIfAbsent(r.origin(), k ->
                    ready(channels.get(r.source()),r.owner()))) continue;
            if (reachable.computeIfAbsent(r.connection(), k -> ready(channels.get(r.application()),r.owner()))) {
                routes.enqueue(r);
                chosen.add(r.turn());
            }
        }
    }

    private boolean ready(ChannelEndpoint app,String owner) {
        return app!=null && accounts.active(owner) && "LISTENING".equals(app.status(owner));
    }

    /** Check the actual source on its own platform, independently of the private destination. */
    public boolean validSource(ChannelMapper.Connection target, ChannelMapper.WorkNotice notice) {
        if (notice.questionEvent()==null) return true;
        var event=channel.turn(notice.sourceTurn()).filter(e->e.ownerId().equals(target.ownerId())
                && e.id().equals(notice.questionEvent()) && "ASK".equals(e.decision()) && channel.mayReply(e));
        if (event.isEmpty()) return false;
        var source=channel.connection(target.ownerId(),event.get().connectionId()).filter(ChannelMapper.Connection::enabled);
        return source.isPresent() && endpoints.stream().filter(e->e.application().equals(source.get().application()))
                .anyMatch(e->e.configuredFor(target.ownerId()) && e.currentQuestion(source.get(),event.get()));
    }

    @Mapper
    interface Routes {
        record Route(String owner,UUID turn,UUID connection,long version,String application,String reason,UUID origin,String source) {}

        // Only one route may hold an unresolved or accepted attempt, even after a concurrent restart.
        String AVAILABLE = """
            FROM channel_private_question q JOIN channel_owner_destination d USING(owner_id)
            JOIN conversation_turn t ON t.id=q.turn_id AND t.created_at>=d.automatic_since
            WHERE NOT EXISTS (SELECT FROM channel_work_notice n WHERE n.source_turn_id=q.turn_id
                AND n.question_route IS NOT NULL AND (n.state<>'FAILED' OR n.connection_id=d.connection_id))
            """;

        @Select("""
            SELECT owner_id,turn_id,connection_id,version,application,
                CASE WHEN question_mode='PREFER' THEN 'PREFERRED' WHEN recent IS NOT NULL THEN 'RECENT' ELSE 'DEFAULT' END,
                origin,source
            FROM (
              SELECT q.owner_id,q.turn_id,d.connection_id,d.version,d.application,d.question_mode,q.origin,q.source,
                (SELECT e.received_at FROM channel_event e JOIN channel_owner_entry a ON a.turn_id=e.turn_id AND a.allowed
                 WHERE e.connection_id=d.connection_id AND e.grant_version=d.version AND e.owner_turn
                    AND e.thread_id=d.thread_id AND e.sender_id=d.subject_id AND e.received_at>now()-interval '1 day'
                 ORDER BY e.received_at DESC LIMIT 1) recent
            """ + AVAILABLE + """
            ) candidates
            ORDER BY turn_id,(question_mode='PREFER') DESC,recent DESC NULLS LAST,
                (origin=connection_id) DESC,application
            """)
        java.util.List<Route> pending();

        @Insert("""
            INSERT INTO channel_work_notice(id,owner_id,thread_id,grant_version,source_turn_id,connection_id,
                question_event,work_message_id,question_route)
            SELECT gen_random_uuid(),q.owner_id,d.thread_id,d.version,q.turn_id,d.connection_id,
                   q.question_event,q.work_message_id,#{reason}
            """ + AVAILABLE + """
                AND q.turn_id=#{turn} AND q.owner_id=#{owner} AND d.connection_id=#{connection} AND d.version=#{version}
            ON CONFLICT DO NOTHING
            """)
        void enqueue(Route route);

        @Update("""
            UPDATE channel_owner_link l SET question_mode=#{mode}
            FROM (SELECT id FROM channel_route WHERE owner_id=#{owner} AND id=#{connection}
                   AND version=#{version} FOR UPDATE) c
            WHERE l.owner_id=#{owner} AND l.connection_id=c.id AND l.subject_id IS NOT NULL
            """)
        int preference(String owner,UUID connection,long version,String mode);
    }
}
