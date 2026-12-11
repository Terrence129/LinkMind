package com.linkmind.memory.social;

import com.linkmind.memory.MemoryService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@Service
public class CollaborationSources {
    private final CollaborationSourcesMapper mapper;
    private final MemoryService memory;

    public CollaborationSources(CollaborationSourcesMapper mapper, MemoryService memory) {
        this.mapper = mapper;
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
        String app = required(feed.application(), 128);
        String account = required(feed.account(), 256);
        String channel = required(feed.channel(), 256);
        String label = required(feed.matter(), 256);
        UUID matter = feed.matterId()==null ? UUID.randomUUID() : feed.matterId();
        if (feed.matterId()!=null && !mapper.hasMatter(owner, matter, label)) throw unavailable();
        var found = mapper.insertFeed(id, owner, app, account, channel, matter, label, feed.modelTurn());
        if (found.isEmpty()) throw new ResponseStatusException(CONFLICT,"来源已登记或授权对话不可用");
        return new Registration(id, matter);
    }

    /** The adapter calls this after verifying the origin and speaker; a model cannot create a channel observation. */
    @Transactional
    public Receipt observe(String owner, UUID feed, Event ev) {
        memory.lockVersion(owner);
        String speaker = required(ev.speaker(), 256);
        String name = required(ev.name(), 256);
        String message = required(ev.message(), 512);
        String body = required(ev.text(), 32000);
        if (ev.occurredAt()==null) throw new ResponseStatusException(BAD_REQUEST,"缺少消息时间");
        UUID actor = mapper.upsertActor(UUID.randomUUID(), owner, feed, speaker, name).orElseThrow(this::unavailable);
        UUID newSource = UUID.randomUUID();
        if (ev.original()!=null && !mapper.hasOriginal(feed, ev.original(), body)) throw unavailable();
        var saved = mapper.insertEvent(newSource, feed, message, actor, ev.occurredAt(), body, ev.original());
        if (saved.isEmpty()) {
            var previous = mapper.findEvent(feed, message, actor, ev.occurredAt(), body, ev.original());
            if (previous.isEmpty()) throw new ResponseStatusException(CONFLICT,"同一条渠道消息的内容发生变化");
            return new Receipt(previous.getFirst(), actor);
        }
        if (ev.original()==null) mapper.enqueueObserved(newSource, owner);
        mapper.bumpOwnerVersion(owner);
        return new Receipt(saved.get(), actor);
    }

    // Matching display names carry no identity authority. Only an authenticated owner can confirm this pair.
    @Transactional
    public UUID link(String owner, UUID first, UUID second, String name) {
        if (first==null || second==null || first.equals(second)) throw new ResponseStatusException(BAD_REQUEST,"请选择两个账号");
        memory.lockVersion(owner);
        String confirmedName = required(name, 256);
        var actors = mapper.findPeople(owner, first, second);
        if (actors.size()!=2) throw unavailable();
        var known = actors.stream().filter(Objects::nonNull).distinct().toList();
        if (known.size()>1) throw new ResponseStatusException(CONFLICT,"请先解除原来的身份关联");
        UUID person = known.isEmpty() ? UUID.randomUUID() : known.getFirst();
        boolean mismatch = mapper.hasOtherName(owner, person, confirmedName);
        if (mismatch) throw new ResponseStatusException(CONFLICT,"该人物已登记了其他名称");
        int changed = mapper.link(owner, first, second, person, confirmedName);
        if (changed>0) {
            mapper.recheckRoles(owner, first, second);
            mapper.bumpOwnerVersion(owner);
        }
        return person;
    }

    @Transactional
    public void unlink(String owner, UUID actor) {
        memory.lockVersion(owner);
        if (mapper.unlink(owner, actor)>0) {
            mapper.recheckRoles(owner, actor, actor);
            mapper.bumpOwnerVersion(owner);
        }
    }

    @Transactional
    public void revoke(String owner, UUID feed) {
        memory.lockVersion(owner);
        if (mapper.revokeFeed(owner, feed)>0) {
            mapper.recheckWithdrawnContext(owner);
            mapper.bumpOwnerVersion(owner);
        }
    }

    private String required(String value, int limit) {
        if (value==null || value.isBlank() || value.length()>limit || value.indexOf(0)>=0)
            throw new ResponseStatusException(BAD_REQUEST,"来源字段无效");
        return value.strip();
    }
    private ResponseStatusException unavailable() { return new ResponseStatusException(NOT_FOUND,"来源不可用"); }
}
