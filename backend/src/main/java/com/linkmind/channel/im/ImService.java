package com.linkmind.channel.im;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.linkmind.channel.im.media.ImMedia;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

@Service
@Transactional
public class ImService {
    public record Card(String name, String bio, String avatar) {}
    public record Person(String owner, String username, Card human, Card agent) {}
    public record Member(Person person, String role) {}
    public record RoomAccess(String role, long epoch, long firstSeq, long latestSeq, String kind, boolean draftRequiresReview) {}
    public record Room(String id, String kind, Person peer, String title, String announcement, String invitePolicy,
                       String role, int memberCount, long latestSeq, long readSeq, long unread, boolean pinned,
                       boolean muted, String draft, long draftVersion, Instant updatedAt, Message last,
                       long epoch, boolean canSend, long membershipVersion, long settingsVersion, Long draftEpoch) {}
    public record Message(String id, String roomId, long seq, String owner, String senderKind, Card sender,
                          String clientId, String kind, String text, ImMedia.Descriptor attachment, String url,
                          Double latitude, Double longitude, Person card, String cardKind, List<Message> items,
                          Message reply, boolean favorite, Instant createdAt, Instant recalledAt, String agentOwner,
                          boolean forwarded) {}
    public record Send(String clientId, String kind, String text, String attachmentId, String url, Double latitude,
                       Double longitude, String cardOwner, String cardKind, String replyId, String agentOwner, Long epoch,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long agentGrantVersion,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long agentAudienceRevision) {
        public Send(String clientId, String kind, String text, String attachmentId, String url, Double latitude,
                    Double longitude, String cardOwner, String cardKind, String replyId, String agentOwner, Long epoch,
                    Long agentGrantVersion) {
            this(clientId,kind,text,attachmentId,url,latitude,longitude,cardOwner,cardKind,replyId,agentOwner,epoch,
                    agentGrantVersion,null);
        }
        public Send(String clientId, String kind, String text, String attachmentId, String url, Double latitude,
                    Double longitude, String cardOwner, String cardKind, String replyId) {
            this(clientId,kind,text,attachmentId,url,latitude,longitude,cardOwner,cardKind,replyId,null,null,null);
        }
    }
    record Contact(Person peer, String status, String note, String greeting, boolean blocked) {}
    record State(Person me, List<Contact> contacts, List<Room> rooms) {}
    record Profile(String kind, String name, String bio, String avatar) {}
    record Relationship(String action, String note, String greeting) {}
    record Group(String title, List<String> members, String invitePolicy) {}
    record Update(String action, String title, String announcement, String invitePolicy,
                  List<String> members, String peer, String role, Long epoch, Long settingsVersion) {}
    public record Preferences(Boolean pinned, Boolean muted, Long readSeq, String draft, Long draftVersion,
                       Long membershipVersion, Long draftEpoch, Boolean confirmAudience) {}
    public record DraftReceipt(long draftVersion, Long draftEpoch) {}
    record Forward(String clientId, List<String> messageIds, boolean merged, Long epoch) {}

    private final ImMapper db;
    private final ImMessages messages;
    private final ObjectMapper json;

    ImService(ImMapper db, ImMessages messages, ObjectMapper json) {
        this.db = db;
        this.messages = messages;
        this.json = json;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    State state(String owner) {
        var contacts = db.contacts(owner).stream().map(c ->
                new Contact(person(c.person()), c.status(), c.note(), c.greeting(), c.blocked())).toList();
        return new State(person(db.person(owner)), contacts, rooms(owner));
    }

    List<Person> find(String owner, String q) {
        return db.find(owner, required(q,32)).stream().map(this::person).toList();
    }

    Person profile(String owner, Profile input) {
        db.profile(owner, identity(input.kind), required(input.name,40), text(input.bio,200), text(input.avatar,12));
        db.profileChanged(owner);
        return person(db.person(owner));
    }

    void contact(String owner, String peer, Relationship input) {
        String pair = pair(owner,peer);
        db.lockPair(pair);
        if (db.person(peer)==null) throw missing();
        var mine = db.edge(owner,peer);
        var other = db.edge(peer,owner);
        String status = mine==null ? "NONE" : mine.status();
        String action = required(input.action,16);
        boolean blocked = mine!=null && mine.blocked();
        boolean rejected = other!=null && other.blocked();
        switch (action) {
            case "NOTE" -> {
                if (db.note(owner,peer,text(input.note,60))!=1) throw denied();
                db.changed(owner);
                return;
            }
            case "BLOCK", "REMOVE", "REJECT" -> {
                boolean block = action.equals("BLOCK");
                if (block && blocked) return;
                if (!block && (!status.equals(action.equals("REMOVE") ? "FRIEND" : "INCOMING"))) throw stale();
                // Share the same room lock as a send, before invalidating agent grants.
                String direct = db.direct(pair);
                db.edgeState(owner,peer,"NONE","",block);
                db.edgeState(peer,owner,"NONE","",rejected);
                if (direct!=null && status.equals("FRIEND")) db.bumpEpoch(direct);
            }
            case "UNBLOCK" -> {
                if (!blocked) throw stale();
                db.edgeState(owner,peer,"NONE","",false);
            }
            case "REQUEST" -> {
                if (blocked || rejected) throw denied();
                if (status.equals("OUTGOING")) return;
                if (!status.equals("NONE")) throw stale();
                String greeting = text(input.greeting,200);
                db.edgeState(owner,peer,"OUTGOING",greeting,false);
                db.edgeState(peer,owner,"INCOMING",greeting,false);
            }
            case "ACCEPT" -> {
                if (blocked || rejected || !status.equals("INCOMING") || other==null || !other.status().equals("OUTGOING"))
                    throw stale();
                db.edgeState(owner,peer,"FRIEND","",false);
                db.edgeState(peer,owner,"FRIEND","",false);
            }
            default -> throw bad("请选择好友操作");
        }
        db.changed(owner);
        db.changed(peer);
    }

    Room direct(String owner, String peer) {
        String pair = pair(owner,peer);
        db.lockPair(pair);
        if (db.friends(owner,peer)!=1) throw denied();
        String id = db.direct(pair);
        if (id==null) {
            id = db.create("DIRECT",pair,"","ADMINS");
            db.join(id,owner+","+peer,"MEMBER");
            db.roomChanged(id);
        }
        return rooms(owner,id).getFirst();
    }

    Room group(String owner, Group input) {
        String id = db.create("GROUP",null,required(input.title,60),
                input.invitePolicy==null ? "ALL" : policy(input.invitePolicy));
        db.join(id,owner,"OWNER");
        invite(owner,id,input.members);
        messages.system(owner,id,"创建了群聊");
        db.roomChanged(id);
        return rooms(owner,id).getFirst();
    }

    private void invite(String owner, String room, List<String> members) {
        if (members==null || members.isEmpty() || members.size()>499 || members.size()+db.size(room)>500)
            throw bad("请选取好友，群人数最多 500");
        String ids = ids(members);
        if (db.friends(owner,ids)!=members.size()) throw denied();
        if (db.join(room,ids,"MEMBER")!=members.size()) throw stale();
    }

    public List<Member> members(String owner, String room) {
        List<ImMapper.MemberRow> rows = db.members(owner,id(room));
        if (rows.isEmpty()) throw denied();
        return rows.stream().map(row -> new Member(person(row.person()),row.role())).toList();
    }

    void update(String owner, String room, Update input) {
        var actor = lockRoom(owner,room);
        if (!actor.kind.equals("GROUP")) throw denied();
        checkAudience(actor,input.epoch);
        boolean creator = actor.role.equals("OWNER");
        boolean manager = creator || actor.role.equals("ADMIN");
        String action = required(input.action,16);
        String event;
        switch (action) {
            case "EDIT" -> {
                if (!manager || (!creator && input.invitePolicy!=null)) throw denied();
                if (input.title==null && input.announcement==null && input.invitePolicy==null) throw bad("请选择要更新的群信息");
                if (input.settingsVersion==null) throw bad("请提供群资料版本");
                if (db.edit(room,input.title==null ? null : required(input.title,60),
                        input.announcement==null ? null : text(input.announcement,2000),
                        input.invitePolicy==null ? null : policy(input.invitePolicy),input.settingsVersion)!=1)
                    throw new ResponseStatusException(CONFLICT,"群资料已更新，请重新核对");
                event = input.announcement==null ? "更新了群设置" : "更新了群公告";
            }
            case "INVITE" -> {
                if (!manager && !db.policy(room).equals("ALL")) throw denied();
                invite(owner,room,input.members);
                event = "邀请了 " + input.members.size() + " 位新成员";
            }
            case "LEAVE" -> {
                if (creator) throw bad("退出前请先移交群主或解散群聊");
                db.leave(room,owner);
                db.changed(owner);
                event = "退出了群聊";
            }
            case "DISBAND" -> {
                if (!creator) throw denied();
                db.roomChanged(room);
                db.bumpEpoch(room);
                db.leave(room,null);
                return;
            }
            case "TRANSFER","ROLE","REMOVE" -> {
                String peer = id(input.peer);
                String role = db.role(room,peer);
                if (owner.equals(peer) || role==null || !manager || (!creator && !role.equals("MEMBER"))) throw denied();
                if (action.equals("REMOVE")) {
                    db.leave(room,peer);
                    db.changed(peer);
                    event = "移除了一位成员";
                } else {
                    if (!creator || db.person(peer)==null) throw denied();
                    if (action.equals("TRANSFER")) {
                        db.setRole(room,owner,"MEMBER");
                        db.setRole(room,peer,"OWNER");
                        event = "移交了群主";
                    } else {
                        if (!"ADMIN".equals(input.role) && !"MEMBER".equals(input.role)) throw bad("请选择群角色");
                        if (input.role.equals(role)) return;
                        db.setRole(room,peer,input.role);
                        event = "调整了管理员";
                    }
                }
            }
            default -> throw bad("请选择群操作");
        }
        if (!action.equals("EDIT")) db.bumpEpoch(room);
        messages.system(owner,room,event);
        db.roomChanged(room);
    }

    DraftReceipt preferences(String owner, String room, Preferences input) {
        if (input.membershipVersion==null) throw bad("请提供本次加入会话的版本");
        if (input.draft!=null) {
            text(input.draft,10000);
            if (input.draftVersion==null) throw bad("请提供草稿版本");
            // Lock before reading membership_epoch. A late edit may retain its
            // original audience, but confirmation must describe the current one.
            lockHistory(owner,room);
        }
        var result = db.preferences(owner,id(room),input);
        if (result==null) throw stale();
        db.changed(owner);
        return result;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public List<Room> rooms(String owner) {
        return rooms(owner,null);
    }

    private List<Room> rooms(String owner, String room) {
        var rows = db.rooms(owner,room);
        var latest = messages.latest(owner,room);
        return rows.stream().map(r -> {
            var peer = r.peer()==null ? null : person(r.peer());
            return new Room(r.id(),r.kind(),peer,peer==null ? r.title() : peer.human.name,
                    r.announcement(),r.policy(),r.role(),r.count(),r.latest(),r.read(),r.unread(),
                    r.pinned(),r.muted(),r.draft(),r.version(),r.updated(),latest.get(r.id()),r.epoch(),r.canSend(),
                    r.membershipVersion(),r.settingsVersion(),r.draftEpoch());
        }).toList();
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public RoomAccess lockRoom(String owner, String room) {
        return lock(owner,room,true);
    }

    /** A blocked direct room still has a visible history. This never authorizes sending or a new grant. */
    @Transactional(propagation=Propagation.MANDATORY)
    public RoomAccess lockHistory(String owner, String room) {
        return lock(owner,room,false);
    }

    // Resolve current access after acquiring the row, never from a pre-lock snapshot.
    private RoomAccess lock(String owner, String room, boolean writing) {
        if (db.lock(owner,id(room))==null) throw denied();
        var access = db.access(owner,room,writing);
        if (access==null) throw denied();
        return access;
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    List<Message> sent(String owner, String room, String clientId) {
        if (db.role(id(room),owner)==null) throw denied();
        return messages.sent(owner,room,"HUMAN",required(clientId,100),null);
    }

    Message send(String owner, String room, Send input) {
        var access = lockRoom(owner,room);
        checkAudience(access,input.epoch);
        if (access.draftRequiresReview()) throw new ResponseStatusException(CONFLICT,"请先核对草稿收件人");
        return messages.send(owner,room,"HUMAN",input);
    }

    /** Pair locks are shared by readers and conflict with either direction of a block. */
    @Transactional(propagation=Propagation.MANDATORY)
    public boolean lockAgentAudience(String room, String agent) {
        return db.lockAudience(room,agent);
    }

    /** Only the approved agent dispatch path may call this, under its grant and audience lock. */
    @Transactional(propagation=Propagation.MANDATORY)
    public Message sendAgent(String owner, String room, long epoch, Send input) {
        if (lockRoom(owner,room).epoch!=epoch || db.activeGrant(room,owner,owner,input.attachmentId()!=null)==null) throw stale();
        return messages.send(owner,room,"AGENT",input);
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public List<Message> history(String owner, String room, Long before, Long after, String q, int limit) {
        if (db.role(id(room),owner)==null) throw denied();
        return messages.history(owner,room,before,after,q,limit);
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    public Message message(String owner, String messageId) {
        return messages.one(owner,id(messageId));
    }

    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    List<Message> search(String owner, boolean favorites, String before, String q, int limit) {
        return messages.search(owner,favorites,before,q,limit);
    }

    List<Message> forward(String owner, String room, Forward input) {
        String source = messages.source(owner,input);
        // Acquire both locks in stable order. A simultaneous recall or removal cannot race the copy.
        if (source.compareTo(id(room))<0) lockHistory(owner,source);
        checkAudience(lockRoom(owner,room),input.epoch);
        if (source.compareTo(room)>0) lockHistory(owner,source);
        return messages.forward(owner,source,room,input);
    }

    private static void checkAudience(RoomAccess room, Long epoch) {
        if (epoch==null) throw bad("请提供会话版本");
        if (epoch!=room.epoch)
            throw new ResponseStatusException(CONFLICT,"会话成员或权限已变化，请重新核对");
    }

    void favorite(String owner, String message, boolean favorite) {
        messages.favorite(owner,id(message),favorite);
    }

    void recall(String owner, String message) {
        messages.recall(owner,id(message));
    }

    private Person person(String value) {
        if (value==null) throw missing();
        return json.readValue(value,Person.class);
    }

    private static String pair(String a, String b) {
        if (a.equals(id(b))) throw bad("请选择其他用户");
        return a.compareTo(b)<0 ? a+":"+b : b+":"+a;
    }

    static String id(String value) {
        try {
            if (value!=null && UUID.fromString(value).toString().equals(value)) return value;
        } catch (IllegalArgumentException invalid) {
            // All paths and body references use canonical UUIDs.
        }
        throw bad("无效的标识");
    }

    static String ids(List<String> values) {
        values.forEach(ImService::id);
        if (new HashSet<>(values).size()!=values.size()) throw bad("请勿重复选择");
        return String.join(",",values);
    }

    private static String policy(String value) {
        if (!"ALL".equals(value) && !"ADMINS".equals(value)) throw bad("请选择邀请权限");
        return value;
    }

    static String identity(String value) {
        if (!"HUMAN".equals(value) && !"AGENT".equals(value)) throw bad("请选择名片类型");
        return value;
    }

    static String text(String value, int limit) {
        if (value==null) return "";
        if (value.length()>limit || value.indexOf(0)>=0) throw bad("内容无效或超过 " + limit + " 个字符");
        return value;
    }

    static String required(String value, int limit) {
        var result = text(value,limit).strip();
        if (result.isBlank()) throw bad("内容不能为空");
        return result;
    }

    static ResponseStatusException denied() { return new ResponseStatusException(FORBIDDEN,"当前没有此操作权限"); }
    static ResponseStatusException missing() { return new ResponseStatusException(NOT_FOUND,"内容不存在或已不可用"); }
    static ResponseStatusException stale() { return new ResponseStatusException(CONFLICT,"状态已更改，请刷新后重试"); }
    static ResponseStatusException bad(String reason) { return new ResponseStatusException(BAD_REQUEST,reason); }
}
