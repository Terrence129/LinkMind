package com.linkmind.memory.social;

import com.linkmind.account.AccountAccess;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelEndpoint;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.util.*;


@RestController
@RequestMapping("/api/memory/identities")
record IdentityController(AccountAccess access, CollaborationSources sources, CollaborationSourcesMapper mapper,
                          ChannelMapper channels,List<ChannelEndpoint> endpoints) {
    record Actor(UUID id,String application,String name,String matter,String account,String confirmedName,String basis,String linkedName,
                 @JsonIgnore String accountKey,@JsonIgnore UUID matterId) {}

    @GetMapping
    ResponseEntity<List<Actor>> actors(HttpServletRequest request,@RequestParam(defaultValue="") String query,
                                      @RequestParam(required=false) UUID after) {
        String owner=access.requireWorkspace(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(mapper.actors(owner,query.strip(),after,false));
    }

    record Group(UUID id,String title) {}
    record Reference(UUID thread,String account) {}
    record Entry(UUID id,String application,String name,String account,String matter,String confirmedName,
                 String basis,String linkedName,boolean threadOnly,boolean friend,List<Group> groups,Reference contact) {}
    record Room(UUID id,String title,String application,boolean unavailable) {}
    record Directory(List<Entry> accounts,List<Room> groups) {}

    private static class Person {
        final Actor actor;
        final List<Group> groups=new ArrayList<>();
        String name;
        boolean friend;
        Reference contact;

        Person(Actor actor) {
            this.actor=actor;
            name=actor.name();
        }

        void include(ChannelMapper.Thread thread,String label) {
            boolean direct="direct".equals(thread.kind());
            if (direct || contact==null) contact=new Reference(thread.conversationId(),actor.account());
            if (label!=null && !label.isBlank() && !label.equals(actor.account()) &&
                    (direct || name==null || name.equals(actor.account()))) name=label;
            if (direct) friend=true;
            else if (groups.stream().noneMatch(g->g.id().equals(thread.conversationId())))
                groups.add(new Group(thread.conversationId(),thread.title()));
        }

        Entry entry() {
            return new Entry(actor.id(),actor.application(),name,actor.account(),actor.matter(),actor.confirmedName(),
                    actor.basis(),actor.linkedName(),false,friend,groups,actor.matterId()==null ? contact : null);
        }
    }

    private String directId(ChannelMapper.Connection c,ChannelMapper.Thread t,Map<String,String> ids) {
        return "wechat".equals(c.application()) ? t.threadId() : ids.get(t.threadId());
    }

    private boolean external(ChannelMapper.Connection c,String id,String ownerId) {
        return id!=null && !id.isBlank() && !id.equals(c.ownUsername()) && !id.equals(c.accountId()) && !id.equals(ownerId);
    }

    // Directory reads do not create actors, messages or grants.
    @GetMapping("/directory")
    ResponseEntity<Directory> directory(HttpServletRequest request) {
        String owner=access.requireWorkspace(request);
        var rows=new ArrayList<Entry>();
        var actors=new LinkedHashMap<UUID,Person>();
        var rooms=new LinkedHashMap<UUID,Room>();
        for (var a:mapper.actors(owner,"",null,true)) actors.put(a.id(),new Person(a));
        for (var m:mapper.groups(owner)) {
            var p=actors.get(m.actor());
            if (p==null) continue;
            p.groups.add(new Group(m.room(),m.title()));
            rooms.put(m.room(),new Room(m.room(),m.title(),p.actor.application(),false));
        }
        for (var c:channels.connections(owner)) {
            var reader=reader(owner,c);
            if (reader==null) continue;
            var ids=reader.contactIds(c);
            var linked=channels.ownerLink(owner,c.id()).map(ChannelMapper.OwnerLink::threadId).orElse(null);
            String ownerId="wechat".equals(c.application()) ? linked : ids.getOrDefault(linked==null?"":linked,"");
            var people=new LinkedHashMap<String,Person>();
            for (var p:actors.values()) {
                var a=p.actor;
                if (a.application().equals(c.application()) && a.accountKey().equals(c.accountId())) people.put(a.account(),p);
            }
            var missing=new HashMap<UUID,List<Person>>();
            for (var p:people.values()) if (p.actor.account().equals(p.name))
                missing.computeIfAbsent(p.actor.matterId(),ignored->new ArrayList<>()).add(p);
            for (var t:channels.threads(owner,c.id())) {
                if ("direct".equals(t.kind())) {
                    if (t.threadId().equals(linked)) continue;
                    String id=directId(c,t,ids);
                    if (id==null) rows.add(new Entry(null,c.application(),t.title(),t.threadId(),"好友",null,null,null,true,true,List.of(),null));
                    else if (external(c,id,ownerId)) person(people,c,id).include(t,t.title());
                    continue;
                }
                boolean roster="douyin".equals(c.application());
                var pending=missing.getOrDefault(t.conversationId(),List.of());
                if (!roster && pending.stream().noneMatch(p->!p.friend)) continue;
                try {
                    var labels=reader.memberLabels(c,t.threadId());
                    if (roster) {
                        rooms.put(t.conversationId(),new Room(t.conversationId(),t.title(),c.application(),false));
                        labels.forEach((id,name)->{
                            if (external(c,id,ownerId)) person(people,c,id).include(t,name);
                        });
                    } else for (var p:pending) if (labels.containsKey(p.actor.account())) p.include(t,labels.get(p.actor.account()));
                } catch (RuntimeException unavailable) {
                    if (roster) rooms.put(t.conversationId(),new Room(t.conversationId(),t.title(),c.application(),true));
                }
            }
            for (var p:people.values()) if (p.actor.id()==null) rows.add(p.entry());
        }
        for (var p:actors.values()) if (p.actor.matterId()!=null || p.contact!=null) rows.add(p.entry());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Directory(rows,List.copyOf(rooms.values())));
    }

    private Person person(Map<String,Person> people,ChannelMapper.Connection c,String id) {
        return people.computeIfAbsent(id,key->new Person(new Actor(null,c.application(),key,null,key,null,null,null,c.accountId(),null)));
    }

    private ChannelEndpoint.Reader reader(String owner,ChannelMapper.Connection c) {
        return endpoints.stream().filter(e->e.application().equals(c.application()) && e.configuredFor(owner))
                .map(ChannelEndpoint::reader).findFirst().orElse(null);
    }

    // Re-resolve the selected UID against the owner's current thread before entering the write transaction.
    private CollaborationSources.Contact resolve(String owner,Reference ref) {
        if (ref==null) return null;
        for (var c:channels.connections(owner)) {
            var reader=reader(owner,c);
            if (reader==null) continue;
            var ids=reader.contactIds(c);
            var linked=channels.ownerLink(owner,c.id()).map(ChannelMapper.OwnerLink::threadId).orElse(null);
            String ownerId="wechat".equals(c.application()) ? linked : ids.getOrDefault(linked==null?"":linked,"");
            if (!external(c,ref.account(),ownerId)) continue;
            for (var t:channels.threads(owner,c.id())) {
                if (!t.conversationId().equals(ref.thread()) || t.threadId().equals(linked)) continue;
                String label=null;
                if ("direct".equals(t.kind()) && ref.account().equals(directId(c,t,ids))) label=t.title();
                if ("group".equals(t.kind()) && "douyin".equals(c.application()))
                    label=reader.memberLabels(c,t.threadId()).get(ref.account());
                if (label!=null) return new CollaborationSources.Contact(c.application(),c.accountId(),ref.account(),label);
            }
        }
        throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"账号已不可用，请刷新列表后重新选择");
    }

    record Pair(UUID first,UUID second,String name,Reference firstContact,Reference secondContact) {}

    @PostMapping
    Map<String,UUID> link(HttpServletRequest request,@RequestBody Pair pair) {
        String owner=access.requireWorkspace(request);
        return Map.of("personId",sources.link(owner,pair.first(),pair.second(),pair.name(),
                resolve(owner,pair.firstContact()),resolve(owner,pair.secondContact())));
    }

    @PostMapping("/{actor}/unlink")
    @ResponseStatus(org.springframework.http.HttpStatus.NO_CONTENT)
    void unlink(HttpServletRequest request,@PathVariable UUID actor) { sources.unlink(access.requireWorkspace(request),actor); }
}
