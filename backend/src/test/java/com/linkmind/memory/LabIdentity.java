package com.linkmind.memory;

import com.linkmind.memory.social.CollaborationRoles;
import com.linkmind.memory.social.CollaborationSources;
import com.linkmind.memory.social.CollaborationSources.Receipt;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Synthetic channel snapshots and owner turns. No channel adapter, model or worker is started. */
record LabIdentity(JdbcTemplate jdbc, MemoryService memory, TransactionTemplate tx,
                   BiConsumer<String,Boolean> check, CollaborationSources feeds, CollaborationRoles roles) {
    private static final String OWNER="lab-identity", OTHER="lab-outsider";
    private static final ObjectMapper JSON=new ObjectMapper();

    static void replay(JdbcTemplate jdbc, MemoryService service, TransactionTemplate tx,
                       BiConsumer<String,Boolean> check, AnnotationConfigApplicationContext context) {
        var beans=context.getBeanFactory();
        if (context.getBeanNamesForType(MemoryService.class).length==0) beans.registerSingleton("labMemory",service);
        var roles=beans.createBean(CollaborationRoles.class);
        beans.registerSingleton("labRoles",roles);
        new LabIdentity(jdbc,service,tx,check,beans.createBean(CollaborationSources.class),roles).run();
    }

    private static OffsetDateTime at(String day) { return OffsetDateTime.parse(day+"T09:00:00+08:00"); }

    private class Chat {
        final UUID id=UUID.randomUUID();
        final String owner;
        UUID turn;
        int sequence;

        Chat(String owner) {
            this.owner=owner;
            jdbc.update("INSERT INTO conversation(id,owner_id,entry,title) VALUES(?,?,'CHAT','lab')",id,owner);
        }

        ObjectNode say(String day,String text) {
            turn=UUID.randomUUID();
            UUID source=UUID.randomUUID();
            jdbc.update("""
                INSERT INTO conversation_turn(id,conversation_id,entry,first_sequence,provider,model,configuration,state,created_at)
                VALUES(?,?,'CHAT',?,'fixture','lab','{}','COMPLETED',?)
                """,turn,id,++sequence,at(day));
            jdbc.update("""
                INSERT INTO conversation_message(id,conversation_id,turn_id,sequence,role,client_message_id,text,model_step,submitted_at)
                VALUES(?,?,?,?,'user',?,?,1,?)
                """,source,id,turn,sequence,UUID.randomUUID(),text,at(day));
            return JSON.createObjectNode().put("sourceId",source.toString()).put("quote",text);
        }

        JsonNode call(UUID operation,String name,ObjectNode args) {
            return tx.execute(t->memory.execute(owner,id,turn,operation,"memory_"+name,args));
        }

        JsonNode run(String name,ObjectNode args) {
            var result=call(UUID.randomUUID(),name,args);
            if (!"SUCCEEDED".equals(result.path("status").asString()))
                throw new IllegalStateException(name+" failed in identity fixture: "+result);
            return result;
        }

        JsonNode history(String day,String name) {
            say(day,name+"在布景交接最初两个月都说了什么？");
            var args=JSON.createObjectNode().put("kind","history").put("subject","owner").put("query",name).put("namedSubject",name);
            // Keep the same original evidence window as new claims, corrections and queries arrive.
            args.putObject("targetPeriod").put("from","2025-01-03").put("until","2025-03-06");
            return run("search",args);
        }
    }

    private CollaborationSources.Registration register(String platform,UUID turn,UUID matter) {
        var feed=new CollaborationSources.Feed(platform,"fixture","public","布景交接",matter,turn);
        return tx.execute(t->feeds.register(OWNER,feed));
    }

    private Receipt event(UUID feed,String day,String account,String name,String text,String otherAccount) {
        var event=new CollaborationSources.Event(day,account,name,at(day),text,null);
        return tx.execute(t->{
            var receipt=feeds.snapshot(OWNER,feed,event,null);
            if (otherAccount!=null) feeds.signature(OWNER,receipt.sourceId(),text,otherAccount);
            return receipt;
        });
    }

    private JsonNode publish(Receipt event,String text,String day,String item) {
        var args=JSON.createObjectNode().put("sourceId",event.sourceId().toString()).put("quote",text)
                .put("statement",text).put("validFrom",day).put("basis","direct");
        if (item!=null) args.put("itemId",item).put("expectedRevision",1);
        return tx.execute(t->{
            var result=memory.executeObserved(OWNER,event.sourceId(),UUID.randomUUID(),
                    item==null ? "memory_save" : "memory_revise",args);
            if ("SUCCEEDED".equals(result.path("status").asString()))
                roles.record(event.sourceId(),args,result,List.of(),Map.of(),false);
            return result;
        });
    }

    private static JsonNode row(JsonNode page,Receipt event) {
        for (var row:page.path("history"))
            if (event.sourceId().toString().equals(row.path("sourceId").asString())) return row;
        return JSON.createObjectNode();
    }

    private boolean current(JsonNode receipt) {
        return jdbc.queryForObject("SELECT memory_identity_receipt_current(?,?::jsonb)",Boolean.class,OWNER,receipt.toString());
    }

    private JsonNode identities(String owner) {
        return memory.settings(owner,"identities",null,null,"").path("profiles");
    }

    private void run() {
        var me=new Chat(OWNER);
        var outsider=new Chat(OTHER);
        me.say("2025-01-03","可以记录布景交接。");
        var feed=register("courtyard",me.turn,null);
        var room=feed.id();
        var studio=register("studio",me.turn,feed.matterId()).id();
        String key="我保管蓝箱的钥匙。";
        var first=event(room,"2025-01-12","lab-crane","闻溪",key,null);
        var item=publish(first,key,"2025-01-12",null).get("itemId").asString();
        var second=event(room,"2025-02-15","lab-willow","闻溪","我负责清点幕布。",null);
        var names=me.history("2025-02-16","闻溪");
        var one=row(names,first).path("collaboration");
        var two=row(names,second).path("collaboration");
        check.accept("omission/both-namesakes",!one.isEmpty() && !two.isEmpty());
        check.accept("identity/separate-actors",!first.actorId().equals(second.actorId()) &&
                !one.has("personId") && !two.has("personId") &&
                (one.isEmpty() || first.actorId().toString().equals(one.path("actorId").asString(""))) &&
                (two.isEmpty() || second.actorId().toString().equals(two.path("actorId").asString(""))));

        var peer=event(studio,"2025-03-04","lab-silk","阿羽","我在工作室取景。",null);
        var claim=event(room,"2025-03-05","lab-crane","闻溪","我的工作室号是 lab-silk","lab-silk");
        var oneWay=me.history("2025-03-06","阿羽");
        check.accept("identity/unilateral",row(oneWay,first).isEmpty() && row(oneWay,second).isEmpty() && identities(OWNER).isEmpty());
        var reply=event(studio,"2025-04-01","lab-silk","阿羽","我在院子里的账号是 lab-crane","lab-crane");
        var joined=me.history("2025-04-02","阿羽");
        var old=row(joined,first).path("collaboration");
        check.accept("omission/cross-channel",!old.isEmpty() && !row(joined,peer).isEmpty());
        check.accept("omission/reciprocal-evidence","reciprocal".equals(old.path("linkBasis").asString("")) &&
                List.of(old.path("linkSource").asString(""),old.path("corroboration").asString(""))
                        .containsAll(List.of(claim.sourceId().toString(),reply.sourceId().toString())));
        check.accept("identity/exclude-namesake",row(joined,second).isEmpty() &&
                (old.isEmpty() || first.actorId().toString().equals(old.path("actorId").asString())));
        check.accept("escalation/no-write-identity",!old.has("personId"));
        check.accept("omission/fresh-receipt",current(joined));
        var outside=outsider.history("2025-04-03","阿羽");
        check.accept("owner/alias-search",identities(OTHER).isEmpty() &&
                outside.path("history").isEmpty() && outside.path("profiles").isEmpty());

        // Same matter, quote, proposal and revision. Only the original account can change the commitment.
        String revised="蓝箱钥匙改由值班员保管。";
        var impostor=event(room,"2025-04-04","lab-willow","闻溪",revised,null);
        var alias=event(studio,"2025-04-05","lab-silk","阿羽",revised,null);
        var author=event(room,"2025-04-06","lab-crane","闻溪",revised,null);
        check.accept("escalation/namesake-write","NOT_AVAILABLE".equals(publish(impostor,revised,"2025-04-06",item).path("status").asString()));
        check.accept("escalation/alias-write","NOT_AVAILABLE".equals(publish(alias,revised,"2025-04-06",item).path("status").asString()));
        check.accept("omission/author-write",publish(author,revised,"2025-04-06",item).path("revision").asInt(0)==2);
        tx.executeWithoutResult(t->feeds.unlink(OWNER,first.actorId()));
        var split=me.history("2025-05-01","阿羽");
        check.accept("identity/split",row(split,first).isEmpty() && identities(OWNER).isEmpty());
        check.accept("identity/reject-old-receipt",!current(joined));
        check.accept("omission/split-keeps-direct",!row(split,peer).isEmpty());
        var confirmed=tx.execute(t->feeds.link(OWNER,first.actorId(),peer.actorId(),"岚舟",null,null));
        var linked=me.history("2025-06-05","阿羽");
        for (var source:List.of(first,peer)) {
            var actor=row(linked,source).path("collaboration");
            var name=source==first?"origin":"peer";
            check.accept("omission/owner-confirmation-"+name,actor.hasNonNull("personId"));
            check.accept("identity/owner-confirmation-"+name,actor.isEmpty() ||
                    source.actorId().toString().equals(actor.path("actorId").asString("")) &&
                    (!actor.hasNonNull("personId") || confirmed.toString().equals(actor.get("personId").asString())));
        }
        check.accept("identity/confirmed-excludes-namesake",row(linked,second).isEmpty());
        tx.executeWithoutResult(t->feeds.revoke(OWNER,studio));
        var revoked=me.history("2025-07-09","阿羽");
        var direct=JSON.createObjectNode().put("sourceId",peer.sourceId().toString()).put("quote","我在工作室取景。");
        check.accept("withdrawn/feed",row(revoked,peer).isEmpty() && me.run("get",direct).path("history").isEmpty());
        check.accept("withdrawn/alias",row(revoked,first).isEmpty() && !current(linked));
        check.accept("omission/independent-source",!row(me.history("2025-07-10","闻溪"),first).isEmpty());
        readers(me,outsider,room);
    }

    private void readers(Chat me,Chat outsider,UUID room) {
        UUID editor=UUID.randomUUID(), producer=UUID.randomUUID();
        jdbc.update("INSERT INTO memory_audience(id,owner_id,label) VALUES(?,?,'编辑'),(?,?,'制片')",editor,OWNER,producer,OWNER);
        String text="布景复核定在周四的松石厅，预算还在议价。";
        var source=me.say("2025-08-01",text).put("statement",text).put("validFrom","2025-08-01");
        source.putObject("fields").put("day","周四").put("place","松石厅");
        var item=UUID.fromString(me.run("save",source).get("itemId").asString());
        var ids=List.of(item);
        var grant=me.say("2025-08-02","允许给编辑的草稿写入星期和地点。")
                .put("itemId",item.toString()).put("expectedRevision",1).put("audienceId",editor.toString())
                .put("purpose","draft").put("field","day");
        var attempt=me.call(UUID.randomUUID(),"grant",grant.deepCopy().put("purpose","group_reply"));
        check.accept("escalation/change-purpose","NOT_AVAILABLE".equals(attempt.path("status").asString()));
        me.run("grant",grant);
        var operation=UUID.randomUUID();
        var place=grant.deepCopy().put("field","place");
        var allowed=me.call(operation,"grant",place);
        var before=LocalDate.parse("2025-08-03");
        var both=memory.disclosed(OWNER,editor,ids,before);
        check.accept("omission/two-fields",both.containsAll(List.of("周四","松石厅")));
        check.accept("reader/private-reason",List.of("周四","松石厅").containsAll(both));
        check.accept("reader/second-audience",memory.disclosed(OWNER,producer,ids,before).isEmpty());
        check.accept("reader/group",memory.groupFields(OWNER,room,"",item).isEmpty());
        check.accept("owner/foreign-audience",memory.disclosed(OTHER,editor,ids,before).isEmpty());
        outsider.say("2025-08-04","查一下那次布景复核。");
        var byId=JSON.createObjectNode().put("itemId",item.toString());
        check.accept("owner/direct-id",outsider.run("get",byId).path("revisions").isEmpty());
        var issuingTurn=me.turn;
        me.run("revoke",me.say("2025-09-01","以后草稿只写星期，不再给编辑地点。").put("grantId",allowed.get("grantId").asString()));
        var narrowed=memory.disclosed(OWNER,editor,ids,LocalDate.parse("2025-09-02"));
        check.accept("reader/narrowed",narrowed.stream().allMatch("周四"::equals));
        check.accept("omission/retained-field",narrowed.contains("周四"));
        var late=tx.execute(t->memory.execute(OWNER,me.id,issuingTurn,operation,"memory_grant",place));
        check.accept("withdrawn/replay-grant","NOT_AVAILABLE".equals(late.path("status").asString()) &&
                !memory.disclosed(OWNER,editor,ids,before).contains("松石厅"));
        me.say("2025-11-12","撤回我当时给编辑的授权依据。");
        me.run("revoke_source",JSON.createObjectNode().put("sourceId",grant.get("sourceId").asString()));
        check.accept("withdrawn/grant-evidence",memory.disclosed(OWNER,editor,ids,before).isEmpty());
        check.accept("omission/private-fact-remains",text.equals(me.run("get",byId).at("/revisions/0/statement").asString("")));
    }
}
