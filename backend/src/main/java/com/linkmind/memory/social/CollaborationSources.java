package com.linkmind.memory.social;

import com.linkmind.memory.MemoryService;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@Service
public class CollaborationSources {
    private final NamedParameterJdbcTemplate db;
    private final MemoryService memory;

    public CollaborationSources(NamedParameterJdbcTemplate db, MemoryService memory) {
        this.db = db;
        this.memory = memory;
    }

    public record Feed(String application, String account, String channel, String matter, UUID matterId, UUID modelTurn) {}
    public record Registration(UUID id, UUID matterId) {}
    public record Event(String message, String speaker, String name, OffsetDateTime occurredAt, String text, UUID original) {}
    public record Receipt(UUID sourceId, UUID actorId) {}

    // The completed owner turn selects the provider authorized to process this feed. Worker turns cannot grant access.
    @Transactional
    public Registration register(String owner, Feed feed) {
        memory.lockVersion(owner);
        UUID id = UUID.randomUUID();
        var params = new MapSqlParameterSource().addValue("id", id).addValue("owner", owner)
                .addValue("app", required(feed.application(),128)).addValue("account",required(feed.account(),256))
                .addValue("channel",required(feed.channel(),256)).addValue("label",required(feed.matter(),256))
                .addValue("matter",feed.matterId()==null ? UUID.randomUUID() : feed.matterId()).addValue("turn",feed.modelTurn());
        if (feed.matterId()!=null && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT FROM memory_social_feed WHERE owner_id=:owner AND matter_id=:matter AND matter_label=:label)
                """,params,Boolean.class))) throw unavailable();
        var found = db.queryForList("""
                INSERT INTO memory_social_feed(id,owner_id,application,account_key,channel_key,matter_id,matter_label,model_turn)
                SELECT :id,:owner,:app,:account,:channel,:matter,:label,:turn FROM conversation_turn t
                JOIN conversation_available c ON c.id=t.conversation_id
                WHERE t.id=:turn AND c.owner_id=:owner AND c.entry IN ('MAIN','CHAT') AND t.state='COMPLETED'
                ON CONFLICT(owner_id,application,account_key,channel_key) DO NOTHING RETURNING id
                """,params,UUID.class);
        if (found.isEmpty()) throw new ResponseStatusException(CONFLICT,"来源已登记或授权对话不可用");
        return new Registration(id, (UUID)params.getValue("matter"));
    }

    /** The adapter calls this after verifying the origin and speaker; a model cannot create a channel observation. */
    @Transactional
    public Receipt observe(String owner, UUID feed, Event ev) {
        memory.lockVersion(owner);
        var p = new MapSqlParameterSource("owner",owner).addValue("feed",feed)
                .addValue("speaker",required(ev.speaker(),256)).addValue("name",required(ev.name(),256))
                .addValue("message",required(ev.message(),512)).addValue("at",ev.occurredAt())
                .addValue("body",required(ev.text(),32000)).addValue("origin",ev.original()).addValue("newActor",UUID.randomUUID());
        if (ev.occurredAt()==null) throw new ResponseStatusException(BAD_REQUEST,"缺少消息时间");
        var actor = db.queryForList("""
                INSERT INTO memory_social_actor(id,owner_id,application,account_key,speaker_key,source_name)
                SELECT :newActor,owner_id,application,account_key,:speaker,:name FROM memory_social_feed
                WHERE id=:feed AND owner_id=:owner AND active
                ON CONFLICT(owner_id,application,account_key,speaker_key)
                    DO UPDATE SET speaker_key=excluded.speaker_key RETURNING id
                """,p,UUID.class);
        if (actor.isEmpty()) throw unavailable();
        p.addValue("actor",actor.getFirst()).addValue("newSource",UUID.randomUUID());
        if (ev.original()!=null && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT FROM memory_social_context origin
                JOIN memory_social_feed f ON f.owner_id=origin.owner_id AND f.matter_id=origin.matter_id
                WHERE f.id=:feed AND origin.source_id=:origin AND origin.origin_id IS NULL AND origin.body=:body
                AND EXISTS(SELECT FROM memory_fragment v WHERE v.source_id=origin.source_id))
                """,p,Boolean.class))) throw unavailable();
        var saved = db.queryForList("""
                INSERT INTO memory_social_event(id,feed_id,external_message,actor_id,occurred_at,body,origin_id)
                VALUES(:newSource,:feed,:message,:actor,:at,:body,:origin) ON CONFLICT DO NOTHING RETURNING id
                """,p,UUID.class);
        if (saved.isEmpty()) {
            var previous = db.queryForList("""
                    SELECT id FROM memory_social_event WHERE feed_id=:feed AND external_message=:message AND actor_id=:actor
                    AND occurred_at=:at AND body=:body AND origin_id IS NOT DISTINCT FROM :origin
                    """,p,UUID.class);
            if (previous.isEmpty()) throw new ResponseStatusException(CONFLICT,"同一条渠道消息的内容发生变化");
            return new Receipt(previous.getFirst(),actor.getFirst());
        }
        if (ev.original()==null) db.update("""
                INSERT INTO memory_job(turn_id,owner_id) VALUES(:newSource,:owner)
                """,p);
        bump(owner);
        return new Receipt(saved.getFirst(),actor.getFirst());
    }

    // Matching display names carry no identity authority. Only an authenticated owner can confirm this pair.
    @Transactional
    public UUID link(String owner, UUID first, UUID second, String name) {
        if (first==null || second==null || first.equals(second)) throw new ResponseStatusException(BAD_REQUEST,"请选择两个账号");
        memory.lockVersion(owner);
        var p = new MapSqlParameterSource("owner",owner).addValue("a",first).addValue("b",second)
                .addValue("name",required(name,256));
        var actors = db.queryForList("""
                SELECT person_id FROM memory_social_actor WHERE owner_id=:owner AND id IN (:a,:b)
                """,p);
        if (actors.size()!=2) throw unavailable();
        var known = actors.stream().map(row -> (UUID)row.get("person_id")).filter(java.util.Objects::nonNull).distinct().toList();
        if (known.size()>1) throw new ResponseStatusException(CONFLICT,"请先解除原来的身份关联");
        UUID person = known.isEmpty() ? UUID.randomUUID() : known.getFirst();
        p.addValue("person",person);
        boolean mismatch = Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT FROM memory_social_actor WHERE owner_id=:owner AND person_id=:person AND person_name<>:name)
                """,p,Boolean.class));
        if (mismatch) throw new ResponseStatusException(CONFLICT,"该人物已登记了其他名称");
        int changed = db.update("""
                UPDATE memory_social_actor SET person_id=:person,person_name=:name,mapping_version=mapping_version+1
                WHERE owner_id=:owner AND id IN (:a,:b) AND person_id IS DISTINCT FROM :person
                """,p);
        if (changed>0) { recheck(p); bump(owner); }
        return person;
    }

    @Transactional
    public void unlink(String owner, UUID actor) {
        memory.lockVersion(owner);
        var p = new MapSqlParameterSource("owner",owner).addValue("a",actor).addValue("b",actor);
        if (db.update("""
                UPDATE memory_social_actor SET person_id=NULL,person_name=NULL,mapping_version=mapping_version+1
                WHERE owner_id=:owner AND id=:a AND person_id IS NOT NULL
                """,p)>0) { recheck(p); bump(owner); }
    }

    private void recheck(MapSqlParameterSource p) {
        db.update("""
                UPDATE memory_job j SET claim_id=NULL,completed_at=NULL,available_at=now()
                FROM memory_social_event e WHERE j.kind='ANALYZE' AND j.owner_id=:owner AND e.id=j.turn_id AND (
                    e.actor_id IN (:a,:b) OR EXISTS (
                        SELECT FROM memory_revision b JOIN memory_social_participant p USING(item_id,revision)
                        WHERE b.basis_source_id=e.id AND p.actor_id IN (:a,:b)))
                """,p);
    }

    @Transactional
    public void revoke(String owner, UUID feed) {
        memory.lockVersion(owner);
        if (db.update("UPDATE memory_social_feed SET active=false WHERE id=:feed AND owner_id=:owner AND active",
                Map.of("feed",feed,"owner",owner))>0) {
            db.update("""
                    UPDATE memory_job j SET claim_id=NULL,completed_at=NULL,available_at=now()
                    FROM memory_social_context s WHERE j.kind='ANALYZE' AND j.owner_id=:owner AND s.source_id=j.turn_id
                      AND EXISTS (SELECT FROM memory_revision b JOIN memory_social_context_dependency d USING(item_id,revision)
                        WHERE b.basis_source_id=s.source_id AND NOT EXISTS (SELECT FROM memory_supported_revision r
                            WHERE r.item_id=d.context_item AND r.revision=d.context_revision))
                    """,Map.of("owner",owner));
            bump(owner);
        }
    }

    private void bump(String owner) {
        db.update("UPDATE memory_owner SET version=version+1 WHERE owner_id=:owner", Map.of("owner",owner));
    }

    private String required(String value, int limit) {
        if (value==null || value.isBlank() || value.length()>limit || value.indexOf(0)>=0)
            throw new ResponseStatusException(BAD_REQUEST,"来源字段无效");
        return value.strip();
    }
    private ResponseStatusException unavailable() { return new ResponseStatusException(NOT_FOUND,"来源不可用"); }
}
