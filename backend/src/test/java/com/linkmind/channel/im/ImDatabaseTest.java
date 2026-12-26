package com.linkmind.channel.im;

import com.linkmind.channel.im.media.ImMedia;
import com.linkmind.conversation.ConversationSchema;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.linkmind.channel.im.ImService.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real transactions and MyBatis mappings. Always use a throwaway schema on the local IM test database. */
@EnabledIfEnvironmentVariable(named="LINKMIND_IM_CORE_TESTS",matches="1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ImDatabaseTest {
    @EnableTransactionManagement static class Transactions {}
    private final String schema = "im_test_"+UUID.randomUUID().toString().replace("-","");
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private JdbcTemplate db;
    private ImService im;
    private ImMedia media;
    private TransactionTemplate tx;
    private String a,b,c;

    @BeforeAll void setup() {
        var env = System.getenv();
        int port = Integer.parseInt(env.get("LINKMIND_DB_PORT"));
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:"+port+"/linkmind_im_core?currentSchema="+schema,
                env.getOrDefault("LINKMIND_DB_USER",System.getProperty("user.name")),env.getOrDefault("LINKMIND_DB_PASSWORD",""));
        var jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE SCHEMA "+schema);
        db = jdbc;
        Flyway.configure().dataSource(ds).schemas(schema).load().migrate();
        var manager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(manager);
        context.registerBean(DataSource.class,()->ds);
        context.registerBean(DataSourceTransactionManager.class,()->manager);
        context.registerBean(TransactionTemplate.class,()->tx);
        context.registerBean(ObjectMapper.class,()->JsonMapper.builder().build());
        context.register(Transactions.class,ImService.class,ImMessages.class,ImMedia.class,ConversationSchema.class);
        context.scan("com.linkmind.persistence");
        context.refresh();
        im = context.getBean(ImService.class);
        media = context.getBean(ImMedia.class);
    }

    @AfterAll void cleanup() {
        context.close();
        if (db!=null) db.execute("DROP SCHEMA "+schema+" CASCADE");
    }

    @BeforeEach void people() {
        a = account();
        b = account();
        c = account();
        friends(a,b);
    }

    private String account() {
        String name = "im_"+UUID.randomUUID().toString().substring(0,16);
        return db.queryForObject("INSERT INTO user_account(username,password_hash) VALUES(?,'synthetic') RETURNING id::text",String.class,name);
    }

    private void friends(String first,String second) {
        im.contact(first,second,new Relationship("REQUEST",null,"hello"));
        im.contact(second,first,new Relationship("ACCEPT",null,null));
    }

    private static Send plain(String text) { return msg(UUID.randomUUID().toString(),text,null); }
    private static Send msg(String client,String text,String reply) {
        return textAt(client,text,reply,1L);
    }

    private static Send textAt(String client,String text,String reply,Long epoch) {
        return new Send(client,"TEXT",text,null,null,null,null,null,null,reply,null,epoch,null);
    }

    private Room view(String owner,String room) {
        return im.rooms(owner).stream().filter(r->r.id().equals(room)).findFirst().orElseThrow();
    }

    private static Update change(Room room,String action,String peer,String role) {
        return new Update(action,null,null,null,null,peer,role,room.epoch(),null);
    }

    private static Update invite(Room room,String member) {
        return new Update("INVITE",null,null,null,List.of(member),null,null,room.epoch(),null);
    }

    private static void rejects(int status, Executable operation) {
        assertEquals(status,assertThrows(ResponseStatusException.class,operation).getStatusCode().value());
    }

    @Test void directoryCardsNotesAndBlockAreScoped() {
        Person person = im.profile(a,new Profile("HUMAN","April","hello","🌱"));
        im.profile(a,new Profile("AGENT","Cedar","helper","🌲"));
        Person card = im.find(b,person.username().toUpperCase(Locale.ROOT)).getFirst();
        assertEquals("April",card.human().name());
        assertEquals("Cedar",card.agent().name());
        assertTrue(im.find(b,"im_").isEmpty());
        im.contact(b,a,new Relationship("NOTE","private",null));
        assertEquals("private",im.state(b).contacts().getFirst().note());
        assertEquals("",im.state(a).contacts().getFirst().note());
        var room = im.direct(a,b);
        assertEquals(room.id(),im.direct(b,a).id());
        im.send(a,room.id(),plain("keep this"));
        im.contact(a,b,new Relationship("BLOCK",null,null));
        assertFalse(im.rooms(b).getFirst().canSend());
        assertTrue(im.find(b,card.username()).isEmpty());
        assertNotNull(tx.execute(status->im.lockHistory(b,room.id())));
        assertThrows(ResponseStatusException.class,()->tx.execute(status->im.lockHistory(c,room.id())));
        assertThrows(ResponseStatusException.class,()->tx.execute(status->im.lockRoom(b,room.id())));
        assertThrows(ResponseStatusException.class,()->im.contact(b,a,new Relationship("REQUEST",null,null)));
        assertThrows(ResponseStatusException.class,()->im.send(b,room.id(),plain("no")));
        assertEquals("keep this",im.history(b,room.id(),null,null,null,50).getFirst().text());
        im.contact(a,b,new Relationship("UNBLOCK",null,null));
        im.contact(b,a,new Relationship("REQUEST",null,"new"));
        im.contact(a,b,new Relationship("REJECT",null,null));
        assertThrows(ResponseStatusException.class,()->im.direct(a,b));
        friends(a,b);
        assertEquals(room.id(),im.direct(a,b).id());
        im.contact(a,b,new Relationship("REMOVE",null,null));
        assertFalse(im.rooms(a).getFirst().canSend());
    }

    @Test void pagingReadWatermarksDraftCasAndConcurrentRetries() throws Exception {
        String room = im.direct(a,b).id();
        Send first = plain("first");
        try (var pool = Executors.newFixedThreadPool(4)) {
            var futures = new ArrayList<java.util.concurrent.Future<Message>>();
            for (int i=0;i<8;i++) futures.add(pool.submit(()->im.send(a,room,first)));
            var ids = new HashSet<String>();
            for (var request : futures) ids.add(request.get().id());
            assertEquals(1,ids.size());
        }
        assertEquals(1,im.sent(a,room,first.clientId()).size());
        assertTrue(im.sent(b,room,first.clientId()).isEmpty());
        assertTrue(im.sent(a,room,"not-sent").isEmpty());
        assertThrows(ResponseStatusException.class,()->im.sent(c,room,first.clientId()));
        assertThrows(ResponseStatusException.class,()->im.send(a,room,msg(first.clientId(),"changed",null)));
        im.send(a,room,plain("second"));
        im.send(a,room,plain("third"));
        assertEquals(List.of("second","third"),im.history(b,room,null,null,null,2).stream().map(Message::text).toList());
        assertEquals("first",im.history(a,room,2L,null,null,2).getFirst().text());
        assertEquals("second",im.history(b,room,null,1L,null,1).getFirst().text());
        assertEquals(3,im.state(b).rooms().getFirst().unread());
        assertEquals(0,im.state(a).rooms().getFirst().unread());
        assertEquals(1,im.preferences(b,room,new Preferences(true,true,2L,"draft",0L,1L,1L,false)).draftVersion());
        assertThrows(ResponseStatusException.class,()->im.preferences(b,room,new Preferences(null,null,null,"old",0L,1L,1L,false)));
        im.preferences(b,room,new Preferences(null,null,1L,null,null,1L,null,false));
        var view = im.state(b).rooms().getFirst();
        assertEquals(1,view.unread());
        assertEquals("draft",view.draft());
        assertTrue(view.muted() && view.pinned());
        assertEquals("",im.state(a).rooms().getFirst().draft());
        assertEquals("third",view.last().text());
        assertThrows(ResponseStatusException.class,()->im.history(c,room,null,null,null,50));
    }

    @Test void recallClearsQuoteSearchAndFavoriteButNotExplicitCopy() {
        String room = im.direct(a,b).id();
        String group = im.group(a,new Group("Plan",List.of(b),"ADMINS")).id();
        var source = im.send(a,room,plain("needle-one"));
        var reply = im.send(b,room,msg("client","needle-two",source.id()));
        assertEquals(source.id(),reply.reply().id());
        assertThrows(ResponseStatusException.class,()->im.send(a,group,msg("cross","no",source.id())));
        im.favorite(b,source.id(),true);
        assertTrue(im.message(b,source.id()).favorite());
        assertFalse(im.message(a,source.id()).favorite());
        assertEquals(1,im.search(b,true,null,"one",50).size());
        assertEquals(2,im.search(a,false,null,"NEEDLE",50).size());
        assertEquals(1,im.search(a,false,reply.id(),"needle",50).size());
        var request = new Forward("copy",List.of(source.id(),reply.id()),true,1L);
        var copy = im.forward(b,group,request).getFirst();
        assertEquals(2,copy.items().size());
        assertTrue(copy.forwarded());
        assertTrue(copy.items().stream().allMatch(Message::forwarded));
        assertFalse(source.forwarded());
        assertFalse(copy.items().getFirst().favorite());
        assertNull(copy.items().getLast().reply());
        assertEquals(copy.id(),im.forward(b,group,request).getFirst().id());
        assertThrows(ResponseStatusException.class,()->im.recall(b,source.id()));
        im.recall(a,source.id());
        assertNotNull(im.message(b,reply.id()).reply().recalledAt());
        assertTrue(im.message(b,reply.id()).reply().text().isEmpty());
        assertTrue(im.search(b,true,null,"",50).isEmpty());
        assertTrue(im.history(a,room,null,null,"needle-one",50).isEmpty());
        assertEquals("needle-one",im.message(a,copy.id()).items().getFirst().text());
        assertThrows(ResponseStatusException.class,()->im.forward(b,group,new Forward("again",List.of(source.id()),false,1L)));
        assertThrows(ResponseStatusException.class,()->im.message(c,copy.id()));
    }

    @Test void groupRoleChecksAndMembershipBoundaries() {
        friends(a,c);
        friends(b,c);
        String room = im.group(a,new Group("team",List.of(b),"ADMINS")).id();
        Message old = im.send(a,room,plain("before"));
        Update invite = invite(view(b,room),c);
        assertThrows(ResponseStatusException.class,()->im.update(b,room,invite));
        im.update(a,room,change(view(a,room),"ROLE",b,"ADMIN"));
        im.update(b,room,invite(view(b,room),c));
        assertThrows(ResponseStatusException.class,()->im.message(c,old.id()));
        assertThrows(ResponseStatusException.class,()->im.update(b,room,change(view(b,room),"REMOVE",a,null)));
        im.update(b,room,new Update("EDIT","renamed","notice",null,null,null,null,view(b,room).epoch(),1L));
        assertEquals("notice",im.rooms(c).getFirst().announcement());
        assertEquals(3,im.members(c,room).size());
        Message shared = im.send(b,room,textAt("shared","during",null,view(b,room).epoch()));
        assertEquals("during",im.message(c,shared.id()).text());
        im.update(b,room,change(view(b,room),"REMOVE",c,null));
        assertThrows(ResponseStatusException.class,()->im.message(c,shared.id()));
        im.update(a,room,invite(view(a,room),c));
        assertThrows(ResponseStatusException.class,()->im.message(c,shared.id()));
        assertThrows(ResponseStatusException.class,()->im.update(a,room,change(view(a,room),"LEAVE",null,null)));
        im.update(a,room,change(view(a,room),"TRANSFER",b,null));
        im.update(a,room,change(view(a,room),"LEAVE",null,null));
        assertThrows(ResponseStatusException.class,()->im.update(c,room,change(view(c,room),"DISBAND",null,null)));
        im.update(b,room,change(view(b,room),"DISBAND",null,null));
        assertTrue(im.rooms(c).isEmpty());
    }

    private ImMedia.Descriptor upload(String owner, String room, long epoch, byte[] bytes) throws Exception {
        return media.upload(owner,UUID.fromString(room),epoch,new MultipartFile() {
            public String getName() {return "file";}
            public String getOriginalFilename() {return "notes.txt";}
            public String getContentType() {return "text/plain";}
            public boolean isEmpty() {return bytes.length==0;}
            public long getSize() {return bytes.length;}
            public byte[] getBytes() {return bytes;}
            public java.io.InputStream getInputStream() {return new java.io.ByteArrayInputStream(bytes);}
            public void transferTo(java.io.File target) {throw new UnsupportedOperationException();}
        });
    }

    @Test void mediaOwnershipForwardAuthorizationAndCopies() throws Exception {
        friends(b,c);
        String ab = im.direct(a,b).id(), bc = im.direct(b,c).id();
        byte[] bytes = "Synthetic notes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var file = upload(a,ab,1,bytes);
        var input = new Send("file","FILE","",file.id(),null,null,null,null,null,null,null,1L,null);
        assertThrows(ResponseStatusException.class,()->im.send(b,ab,input));
        rejects(400,()->im.send(a,ab,new Send("bad","IMAGE","",file.id(),null,null,null,null,null,null,null,1L,null)));
        var message = im.send(a,ab,input);
        assertEquals(file,message.attachment());
        assertEquals(message.id(),im.send(a,ab,input).id());
        var reuse = new Send("rebind","FILE","",file.id(),null,null,null,null,null,null,null,1L,null);
        rejects(404,()->im.send(a,ab,reuse));
        assertArrayEquals(bytes,media.read(b,UUID.fromString(message.id()),file.id()));
        assertThrows(ResponseStatusException.class,()->media.read(c,UUID.fromString(message.id()),file.id()));
        assertThrows(ResponseStatusException.class,()->im.send(b,bc,input));
        var merged = im.forward(b,bc,new Forward("digest",List.of(message.id()),true,1L)).getFirst();
        assertArrayEquals(bytes,media.read(c,UUID.fromString(merged.id()),file.id()));
        im.recall(a,message.id());
        assertThrows(ResponseStatusException.class,()->media.read(b,UUID.fromString(message.id()),file.id()));
        assertArrayEquals(bytes,media.read(c,UUID.fromString(merged.id()),file.id()));
        im.recall(b,merged.id());
        assertThrows(ResponseStatusException.class,()->media.read(c,UUID.fromString(merged.id()),file.id()));
    }

    @Test void typedPayloadsRejectUnsupportedAndInvalidContent() {
        String room = im.direct(a,b).id();
        assertThrows(ResponseStatusException.class,()->im.send(a,room,new Send("1","SYSTEM","unsafe",null,null,null,null,null,null,null,null,1L,null)));
        assertThrows(ResponseStatusException.class,()->im.send(a,room,new Send("2","LINK","",null,"javascript:abc",null,null,null,null,null,null,1L,null)));
        assertThrows(ResponseStatusException.class,()->im.send(a,room,new Send("3","LOCATION","",null,null,100.,0.,null,null,null,null,1L,null)));
        assertThrows(ResponseStatusException.class,()->im.send(a,room,new Send("4","CARD","",null,null,null,null,c,"HUMAN",null,null,1L,null)));
        Send link = new Send("5","LINK","",null,"https://example.org/docs",null,null,null,null,null,null,1L,null);
        assertEquals(link.url(),im.send(a,room,link).url());
        assertEquals(35.1,im.send(a,room,new Send("6","LOCATION","park",null,null,35.1,100.,null,null,null,null,1L,null)).latitude());
        assertEquals("AGENT",im.send(a,room,new Send("7","CARD","",null,null,null,null,a,"AGENT",null,null,1L,null)).cardKind());
        assertEquals("🙂",im.send(a,room,new Send("8","EMOJI","🙂",null,null,null,null,null,null,null,null,1L,null)).text());
        var originals = im.history(a,room,null,null,"",10).stream().map(Message::id).toList();
        var request = new Forward("individual",originals,false,1L);
        var result = im.forward(b,room,request);
        assertEquals(List.of("LINK","LOCATION","CARD","EMOJI"),result.stream().map(Message::kind).toList());
        assertEquals(result,im.forward(b,room,request));
    }

    @Test void agentIsSeparateAndExplicitAddressIsNotForwarded() throws Exception {
        String room = im.direct(a,b).id();
        String group = im.group(a,new Group("small",List.of(b),"ALL")).id();
        var directed = new Send("ask","TEXT","please",null,null,null,null,null,null,null,b,1L,1L,0L);
        assertThrows(ResponseStatusException.class,()->im.send(a,room,directed));
        assertThrows(ResponseStatusException.class,()->tx.execute(status->im.sendAgent(b,room,1,plain("no"))));
        db.update("INSERT INTO im_agent_grant(room_id,owner,mode,media,from_seq,version) VALUES(?::uuid,?::uuid,'ACTIVE',false,1,1)",room,b);
        var file = upload(a,room,1,new byte[]{1,2,3});
        var deniedMedia = new Send("ask-file","FILE","",file.id(),null,null,null,null,null,null,b,1L,1L,0L);
        assertThrows(ResponseStatusException.class,()->im.send(a,room,deniedMedia));
        var request = im.send(a,room,directed);
        assertEquals(1,db.queryForObject("SELECT count(*) FROM im_address WHERE message_id=?::uuid",Integer.class,request.id()));
        assertEquals(b,request.agentOwner());
        assertEquals("",im.message(b,request.id()).clientId());
        var copies = im.forward(b,group,new Forward("forward",List.of(request.id()),false,1L));
        assertNull(copies.getFirst().agentOwner());
        assertTrue(copies.getFirst().forwarded());
        Message response = tx.execute(status->im.sendAgent(b,room,1,plain("answer")));
        assertNotNull(response);
        assertEquals("AGENT",response.senderKind());
        assertEquals(im.state(b).me().agent(),response.sender());
        assertThrows(ResponseStatusException.class,()->im.recall(b,response.id()));
        assertThrows(ResponseStatusException.class,()->tx.execute(status->im.sendAgent(b,room,2,plain("wrong version"))));
        im.contact(a,b,new Relationship("BLOCK",null,null));
        assertEquals("OFF",db.queryForObject("SELECT mode FROM im_agent_grant WHERE room_id=?::uuid",String.class,room));
        assertThrows(ResponseStatusException.class,()->tx.execute(status->im.sendAgent(b,room,1,plain("late"))));
    }

    @Test void clientKeysAreScopedAndOfflineSendsCannotReviveEarlierMembership() {
        String room = im.direct(a,b).id();
        var group = im.group(a,new Group("One",List.of(b),null));
        var text = msg("same","one",null);
        var first = im.send(a,room,text);
        var second = im.send(a,group.id(),text);
        assertNotEquals(first.id(),second.id());
        assertNotEquals(first.id(),im.send(b,room,text).id());
        var queued = new Send("later","TEXT","private",null,null,null,null,null,null,null,null,group.epoch(),null);
        im.update(a,group.id(),change(group,"ROLE",b,"ADMIN"));
        assertThrows(ResponseStatusException.class,()->im.send(a,group.id(),queued));
        assertThrows(ResponseStatusException.class,()->im.forward(a,group.id(),
                new Forward("resume",List.of(first.id()),false,group.epoch())));
        assertTrue(im.sent(a,group.id(),"later").isEmpty());
    }

    @Test void audienceCannotBeOmittedAfterTheRecipientSetChanges() {
        friends(a,c);
        var group = im.group(a,new Group("Plan",List.of(b),null));
        var room = group.id();
        var original = im.send(a,room,plain("private source"));
        var delayedRemoval = change(group,"REMOVE",b,null);
        im.update(a,room,invite(group,c));
        var current = view(a,room);
        assertTrue(current.epoch()>group.epoch());
        rejects(409,()->im.update(a,room,delayedRemoval));
        rejects(400,()->im.update(a,room,new Update("REMOVE",null,null,null,null,b,null,null,null)));
        rejects(409,()->im.send(b,room,textAt("old","private",null,group.epoch())));
        rejects(400,()->im.send(b,room,textAt("old","private",null,null)));
        for (boolean merged : List.of(true,false)) {
            rejects(409,()->im.forward(b,room,new Forward("copy",List.of(original.id()),merged,group.epoch())));
            rejects(400,()->im.forward(b,room,new Forward("copy",List.of(original.id()),merged,null)));
        }
        assertTrue(im.search(c,false,null,"private",50).isEmpty());
        assertEquals(current.latestSeq(),view(c,room).latestSeq());
        var confirmed = im.send(b,room,textAt("new","shared",null,current.epoch()));
        assertEquals(confirmed.id(),view(c,room).last().id());
    }

    @Test void membershipVersionsSeparatePreviousDraftReadStateAndRoleActionsAcrossRejoins() {
        var group = im.group(a,new Group("Join",List.of(b),null));
        var room = group.id();
        var initial = view(b,room);
        var oldDraft = new Preferences(true,true,99L,"before leaving",initial.draftVersion(),initial.membershipVersion(),initial.epoch(),false);
        var oldRole = change(group,"ROLE",b,"ADMIN");
        im.update(b,room,change(initial,"LEAVE",null,null));
        im.update(a,room,invite(view(a,room),b));
        var now = view(b,room);
        assertEquals(initial.draftVersion(),now.draftVersion());
        assertTrue(now.membershipVersion()>initial.membershipVersion());
        rejects(409,()->im.preferences(b,room,oldDraft));
        rejects(409,()->im.preferences(b,room,new Preferences(true,true,99L,null,null,initial.membershipVersion(),null,false)));
        rejects(400,()->im.preferences(b,room,new Preferences(null,null,null,"old",0L,null,1L,false)));
        rejects(409,()->im.update(a,room,oldRole));
        assertEquals(now,view(b,room));
        var draft = new Preferences(false,false,null,"fresh",now.draftVersion(),now.membershipVersion(),now.epoch(),false);
        assertEquals(1,im.preferences(b,room,draft).draftVersion());
        rejects(409,()->im.preferences(b,room,draft));
        assertEquals("fresh",view(b,room).draft());
        // Other people joining the room should not break this member's existing editor.
        friends(a,c);
        im.update(a,room,invite(view(a,room),c));
        assertEquals(2,im.preferences(b,room,new Preferences(null,null,null,"new",1L,now.membershipVersion(),now.epoch(),false)).draftVersion());
    }

    @Test void staleGroupEditsCannotOverwriteNewerAnnouncementsOrReviveInvitations() {
        friends(a,c);
        var group = im.group(a,new Group("Notice",List.of(b),"ALL"));
        var room = group.id();
        var delayed = invite(group,c);
        var change = new Update("EDIT",null,"current",null,null,null,null,group.epoch(),group.settingsVersion());
        im.update(a,room,change);
        var updated = view(a,room);
        assertEquals(group.epoch(),updated.epoch());
        assertTrue(updated.settingsVersion()>group.settingsVersion());
        rejects(409,()->im.update(a,room,new Update("EDIT",null,"old",null,null,null,null,group.epoch(),group.settingsVersion())));
        rejects(400,()->im.update(a,room,new Update("EDIT",null,"unversioned",null,null,null,null,group.epoch(),null)));
        assertEquals("current",view(b,room).announcement());
        for (String policy : List.of("ADMINS","ALL")) {
            var snapshot = view(a,room);
            im.update(a,room,new Update("EDIT",null,null,policy,null,null,null,snapshot.epoch(),snapshot.settingsVersion()));
        }
        rejects(409,()->im.update(a,room,delayed));
        assertEquals(2,view(b,room).memberCount());
    }

    @Test void aDelayedMentionCannotTargetANewGrantWhileNormalRepliesStillWork() {
        String room = im.direct(a,b).id();
        db.update("INSERT INTO im_agent_grant(room_id,owner,mode,media,from_seq,version) VALUES(?::uuid,?::uuid,'ACTIVE',false,1,1)",room,b);
        var previous = tx.execute(status->im.sendAgent(b,room,1,plain("answer")));
        var old = new Send("old","TEXT","address",null,null,null,null,null,null,null,b,1L,1L,0L);
        db.update("UPDATE im_agent_grant SET mode='OFF',version=2 WHERE room_id=?::uuid",room);
        rejects(403,()->im.send(a,room,old));
        db.update("UPDATE im_agent_grant SET mode='ACTIVE',version=3,from_seq=2 WHERE room_id=?::uuid",room);
        rejects(409,()->im.send(a,room,old));
        rejects(400,()->im.send(a,room,new Send("old","TEXT","address",null,null,null,null,null,null,null,b,1L,null)));
        assertTrue(im.sent(a,room,old.clientId()).isEmpty());
        var reply = im.send(a,room,msg("comment","human reply",previous.id()));
        assertEquals(previous.id(),reply.reply().id());
        assertEquals(0,db.queryForObject("SELECT count(*) FROM im_address WHERE agent_owner=?::uuid",Integer.class,b));
        var current = im.send(a,room,new Send("new","TEXT","new request",null,null,null,null,null,null,null,b,1L,3L,0L));
        assertEquals(3,db.queryForObject("SELECT grant_version FROM im_address WHERE message_id=?::uuid",Long.class,current.id()));
    }

    @Test void draftAudienceSurvivesRefreshEditsAndChangingMembershipUntilExplicitConfirmation() {
        friends(a,c);
        var initial=im.group(a,new Group("draft",List.of(b),"ALL"));
        String room=initial.id();
        long join=initial.membershipVersion();
        var first=new Preferences(null,null,null,"private",0L,join,initial.epoch(),false);
        assertEquals(initial.epoch(),im.preferences(a,room,first).draftEpoch());
        im.update(a,room,invite(initial,c));
        long next=view(a,room).epoch();
        assertEquals(initial.epoch(),view(a,room).draftEpoch());
        var send=textAt("late","private",null,next);
        rejects(409,()->im.send(a,room,send));
        rejects(409,()->im.preferences(a,room,new Preferences(null,null,null,"private",1L,join,next,false)));
        var review=new Preferences(null,null,null,"private",1L,join,next,true);
        im.update(a,room,change(view(a,room),"ROLE",b,"ADMIN"));
        rejects(409,()->im.preferences(a,room,review));
        var current=view(a,room);
        assertEquals("private",current.draft());
        // A pre-V181 draft has no proof. Ordinary edits must retain that fact.
        db.update("UPDATE im_member SET draft_epoch=NULL WHERE room_id=?::uuid AND owner=?::uuid",room,a);
        var unknown=new Preferences(null,null,null,"edited",1L,join,null,false);
        assertNull(im.preferences(a,room,unknown).draftEpoch());
        rejects(409,()->im.send(a,room,textAt("unknown","edited",null,current.epoch())));
        var confirmed=new Preferences(null,null,null,"edited",2L,join,current.epoch(),true);
        assertEquals(current.epoch(),im.preferences(a,room,confirmed).draftEpoch());
        rejects(409,()->im.preferences(a,room,confirmed));
        var sent=im.send(a,room,textAt("new","edited",null,current.epoch()));
        assertEquals("edited",im.message(c,sent.id()).text());
        // A different device explicitly retained its earlier unsynced copy.
        im.preferences(a,room,new Preferences(null,null,null,"offline",3L,join,initial.epoch(),false));
        assertEquals(initial.epoch(),view(a,room).draftEpoch());
        rejects(409,()->im.send(a,room,textAt("offline","offline",null,current.epoch())));
    }

    @Test void stagedMediaCannotMoveAcrossRoomsOrAudienceChangesEvenWithUpdatedSendEpoch() throws Exception {
        friends(a,c);
        var group=im.group(a,new Group("staged",List.of(b),"ALL"));
        String room=group.id();
        byte[] bytes={1,2,3};
        var staged=upload(a,room,group.epoch(),bytes);
        var agentOnly=media.ingest(a,"note.txt",bytes);
        var original=new Send("room","FILE","",staged.id(),null,null,null,null,null,null,null,group.epoch(),null);
        rejects(404,()->im.send(a,im.direct(a,b).id(),original));
        rejects(404,()->im.send(a,room,new Send("agent","FILE","",agentOnly.id(),null,null,null,null,null,null,null,group.epoch(),null)));
        im.update(a,room,invite(group,c));
        var current=view(a,room);
        rejects(409,()->upload(a,room,group.epoch(),bytes));
        rejects(409,()->im.send(a,room,original));
        rejects(404,()->im.send(a,room,new Send("room","FILE","",staged.id(),null,null,null,null,null,null,null,current.epoch(),null)));
        var fresh=upload(a,room,current.epoch(),bytes);
        var published=im.send(a,room,new Send("fresh","FILE","",fresh.id(),null,null,null,null,null,null,null,current.epoch(),null));
        assertArrayEquals(bytes,media.read(c,UUID.fromString(published.id()),fresh.id()));
    }

    @Test void aPublicAnswerDependsOnEveryRecipientWhileHumanMessagesDoNot() {
        friends(a,c);
        String room=im.group(a,new Group("group",List.of(b,c),"ALL")).id();
        db.update("INSERT INTO im_agent_grant(room_id,owner,mode,media,from_seq,version) VALUES(?::uuid,?::uuid,'ACTIVE',false,1,1)",room,b);
        var ask=new Send("ask","TEXT","ask",null,null,null,null,null,null,null,b,1L,1L,0L);
        var queued=im.send(a,room,ask);
        var delayed=new Send("late","TEXT","late",null,null,null,null,null,null,null,b,1L,1L,0L);
        im.contact(c,b,new Relationship("BLOCK",null,null));
        rejects(403,()->im.send(a,room,delayed));
        assertEquals("human",im.send(a,room,plain("human")).text());
        im.contact(c,b,new Relationship("UNBLOCK",null,null));
        assertEquals("CANCELED",db.queryForObject("SELECT state FROM im_address WHERE message_id=?::uuid",String.class,queued.id()));
        rejects(409,()->im.send(a,room,delayed));
        rejects(409,()->im.send(b,room,delayed));
        rejects(400,()->im.send(a,room,new Send("absent","TEXT","test",null,null,null,null,null,null,null,b,1L,1L)));
        var fresh=new Send("fresh","TEXT","fresh",null,null,null,null,null,null,null,b,1L,1L,2L);
        var result=im.send(a,room,fresh);
        assertEquals(2L,db.queryForObject("SELECT audience_revision FROM im_address WHERE message_id=?::uuid",Long.class,result.id()));
        assertEquals(queued.id(),im.send(a,room,ask).id());
    }

    @Test void queuedSenderRechecksAfterConcurrentUnfriendAndRejoinHidesOldRetries() throws Exception {
        String room = im.direct(a,b).id();
        CountDownLatch holding = new CountDownLatch(1), attempted = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var removal = pool.submit(()->tx.executeWithoutResult(status->{
                im.lockRoom(a,room);
                holding.countDown();
                try {
                    assertTrue(attempted.await(5,TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                im.contact(a,b,new Relationship("REMOVE",null,null));
            }));
            assertTrue(holding.await(5,TimeUnit.SECONDS));
            var sending = pool.submit(()->{
                attempted.countDown();
                assertThrows(ResponseStatusException.class,()->im.send(b,room,plain("late")));
            });
            removal.get(10,TimeUnit.SECONDS);
            sending.get(10,TimeUnit.SECONDS);
        }
        assertTrue(im.history(a,room,null,null,null,20).isEmpty());
        friends(a,b);
        var group = im.group(a,new Group("renew",List.of(b),null));
        Send earlier = plain("prior membership");
        im.send(b,group.id(),earlier);
        im.update(b,group.id(),change(group,"LEAVE",null,null));
        im.update(a,group.id(),invite(view(a,group.id()),b));
        assertTrue(im.sent(b,group.id(),earlier.clientId()).isEmpty());
        long before = im.rooms(b).stream().filter(r->r.id().equals(group.id())).findFirst().orElseThrow().latestSeq();
        assertThrows(ResponseStatusException.class,()->im.send(b,group.id(),earlier));
        assertEquals(before+1,im.send(b,group.id(),textAt("fresh","fresh",null,view(b,group.id()).epoch())).seq());
    }
}
