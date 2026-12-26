package com.linkmind.channel.im.agents;

import com.linkmind.channel.im.ImService;
import com.linkmind.channel.im.media.ImMedia;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.Sha256;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.*;

import static com.linkmind.channel.im.agents.AgentMapper.*;
import static com.linkmind.channel.im.agents.Delegation.*;

@Service
class AgentRooms {
    private final ImService rooms;
    private final AgentMapper db;
    private final DelegationMapper tasks;
    private final ConversationSchema schema;
    private final OriginMapper origins;
    private final ImMedia media;
    private final ObjectMapper json;

    AgentRooms(ImService rooms,AgentMapper db,DelegationMapper tasks,ConversationSchema schema,
               ImMedia media,ObjectMapper json,OriginMapper origins) {
        this.origins=origins;
        this.rooms=rooms;
        this.db=db;
        this.tasks=tasks;
        this.schema=schema;
        this.media=media;
        this.json=json;
    }

    record Access(long epoch,long version,Mode mode,boolean media) {}
    record Snapshot(long epoch,List<Grant> grants,List<Task> tasks,List<Draft> pending) {}

    @Scheduled(initialDelay=30000,fixedDelay=30000)
    void expire() {
        if (schema.isReady()) {
            tasks.expire(null);
            db.cleanup();
        }
    }

    @Transactional
    public Snapshot snapshot(UUID owner, UUID room) {
        var access=rooms.lockRoom(owner.toString(),room.toString());
        tasks.expire(room);
        return new Snapshot(access.epoch(),db.grants(owner,room),
                tasks.tasks(owner,room).stream().map(DelegationMapper.Stored::view).toList(),db.drafts(owner,room));
    }

    @Transactional
    public Snapshot authorize(UUID owner,UUID room,Access request) {
        require(request.mode()==Mode.ACTIVE || request.mode()==Mode.OFF,"请选择是否允许助手参与");
        set(owner,room,request);
        return snapshot(owner,room);
    }

    void set(UUID owner,UUID room,Access request) {
        var access=rooms.lockRoom(owner.toString(),room.toString());
        if (request.mode()!=Mode.OFF) {
            origins.lock(owner.toString());
            if (!origins.enabled(owner.toString())) throw denied();
        }
        var previous=db.grant(owner,room);
        if (access.epoch()!=request.epoch() || request.version()!=(previous==null ? 0 : previous.version())) throw changed();
        if (previous!=null && previous.mode()==Mode.ACTIVE && request.mode()==Mode.REQUESTED) throw changed();
        if (previous!=null && previous.mode()==request.mode() && previous.media()==request.media()) return;
        if (db.changeGrant(owner,room,request.mode(),request.mode()==Mode.ACTIVE && request.media(),
                access.latestSeq()+1,request.version())!=1) throw changed();
        if (request.mode()==Mode.REQUESTED) db.notifyOwner(owner);
        else db.notifyRoom(room);
    }

    Grant active(UUID owner,UUID room) {
        var grant=db.grant(owner,room);
        if (grant==null || grant.mode()!=Mode.ACTIVE || !origins.enabled(owner.toString())) throw denied();
        return grant;
    }

    // Must run under the room lock. A second login may have withdrawn and reissued either
    // grant without changing the room epoch or an already completed task's version.
    void checkScope(UUID owner,UUID peer,UUID room,long currentEpoch,long epoch,long mine,long theirs,boolean cancel) {
        if (epoch!=currentEpoch || mine<=0 || theirs<=0) throw changed();
        if (!db.reservePair(owner,peer)) throw changed();
        // Start a fresh statement snapshot after taking the same pair lock as BLOCK and UNBLOCK.
        if (db.blocked(owner,peer)) throw denied();
        var a=cancel ? db.grant(owner,room) : active(owner,room);
        var b=cancel ? db.grant(peer,room) : active(peer,room);
        if (a==null || b==null || a.version()!=mine || db.effectiveGrant(owner,peer,b.version())!=theirs) throw changed();
    }

    @Transactional
    public Task submit(UUID owner,UUID room,Create request) {
        var access=rooms.lockRoom(owner.toString(),room.toString());
        require(request.id()!=null && request.peer()!=null && !request.peer().equals(owner),"请选择对方的助手");
        text(request.goal(),500);
        text(request.scope(),1000);
        checkScope(owner,request.peer(),room,access.epoch(),request.epoch(),
                request.myGrantVersion(),request.peerGrantVersion(),false);
        var hash=Sha256.hex(json.writeValueAsString(request));
        var previous=tasks.lock(owner,room,request.id());
        if (previous!=null) {
            if (!previous.initiator().equals(owner) || !hash.equals(previous.hash())) throw changed();
            return previous.view();
        }
        var now=tasks.now();
        require(request.expiresAt()!=null && request.expiresAt().isAfter(now)
                && !request.expiresAt().isAfter(now.plus(Duration.ofDays(90))),"请设置 90 天内的截止时间");
        var window=slot(request.startAt(),request.endAt());
        if (window!=null) window.validate(now);
        if (tasks.submit(owner,room,request,hash)!=1) throw changed();
        return tasks.lock(owner,room,request.id()).view();
    }

    @Transactional
    public Task update(UUID owner,UUID room,UUID id,Change request) {
        var access=rooms.lockRoom(owner.toString(),room.toString());
        var stored=tasks.lock(owner,room,id);
        if (stored==null) throw denied();
        Task task=stored.view();
        if (!task.canRevise()) throw changed();
        // While both memberships continue, an owner can still withdraw after disabling an agent.
        checkScope(owner,task.other(owner),room,access.epoch(),request.epoch(),
                request.myGrantVersion(),request.peerGrantVersion(),request.action()==Action.CANCEL);
        var now=tasks.now();
        Free other=null;
        if (request.action()==Action.AVAILABILITY) {
            String record=tasks.windowFor(id,task.other(owner));
            if (record!=null) other=json.readValue(record,Free.class);
        }
        var next=task.transition(owner,request,now,other);
        if (request.action()==Action.AVAILABILITY) {
            if (other==null) tasks.window(id,owner,request.minutes(),json.writeValueAsString(request.windows()));
            else tasks.forgetWindows(id); // Also consume a non-match. A peer must not probe repeatedly.
        }
        if (tasks.apply(owner,task,request.action(),next,next.confirmedBy().contains(task.initiator()),
                next.confirmedBy().contains(task.peer()))!=1) throw changed();
        return tasks.lock(owner,room,id).view();
    }

    @Transactional
    public List<JsonNode> events(UUID owner,UUID room,UUID id,long after) {
        rooms.lockRoom(owner.toString(),room.toString());
        require(after>=0,"无效的版本");
        return tasks.events(owner,room,id,after).stream().map(json::readTree).toList();
    }

    @Transactional
    public void review(UUID owner,UUID room,UUID id,boolean approve) {
        var sources=new TreeSet<String>();
        if (approve) db.sources(owner,room,id).forEach(source->sources.add(source.toString()));
        // Same canonical ordering as cross-room forwarding, including the actual recipient.
        for (var source:sources.headSet(room.toString())) rooms.lockRoom(owner.toString(),source);
        var access=rooms.lockRoom(owner.toString(),room.toString());
        for (var source:sources.tailSet(room.toString(),false)) rooms.lockRoom(owner.toString(),source);
        if (approve) {
            if (!db.reserveDraft(owner,room,id)) throw changed();
            db.lockSourceGrants(owner,room,id);
            db.lockSourceTasks(owner,room,id);
        }
        var draft=db.take(owner,room,id,approve);
        if (draft==null) throw changed();
        if (approve) {
            if (!origins.canContinue(owner.toString(),draft.turn())
                    || origins.web(owner.toString(),draft.session(),draft.turn(),id).isEmpty()) throw changed();
            var grant=active(owner,room);
            if (grant.version()!=draft.version() || access.epoch()!=draft.epoch()) throw changed();
            JsonNode command=json.readTree(draft.command());
            switch (command.path("kind").asString("")) {
                case "DELEGATE" -> {
                    var request=json.treeToValue(command.path("create"),Create.class);
                    submit(owner,room,request);
                }
                case "PROPOSE", "AVAILABILITY", "CANCEL" -> update(owner,room,UUID.fromString(command.path("id").asString()),
                        json.treeToValue(command.path("change"),Change.class));
                case "MESSAGE" -> {
                    String attachment=Objects.toString(draft.attachmentId(),null);
                    String kind="TEXT";
                    if (attachment!=null) {
                        if (!grant.media()) throw denied();
                        var mime=media.requireOwned(owner.toString(),attachment).mime();
                        kind=mime.startsWith("image/") ? "IMAGE" : mime.startsWith("video/") ? "VIDEO"
                                : mime.startsWith("audio/") ? "VOICE" : "FILE";
                    }
                    rooms.sendAgent(owner.toString(),room.toString(),draft.epoch(),new ImService.Send(
                            "agent-"+id,kind,draft.text(),attachment,null,null,null,null,null,null));
                }
                default -> throw changed();
            }
        }
        db.notifyOwner(owner);
    }
}
