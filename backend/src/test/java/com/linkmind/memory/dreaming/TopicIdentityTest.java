package com.linkmind.memory.dreaming;

import com.linkmind.memory.dreaming.MemoryOrganizerMapper.Member;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TopicIdentityTest {
    @Test void groupIdentitySurvivesNewBatchesAndRenamesButNeverComesFromTitleAlone() {
        var json=new tools.jackson.databind.ObjectMapper();
        var first=new MemoryOrganizerMapper.SourceGroup(UUID.randomUUID(),UUID.randomUUID(),"海 风","海风合唱团","group");
        var second=new MemoryOrganizerMapper.SourceGroup(UUID.randomUUID(),UUID.randomUUID(),"海风","海风","group");
        var row=json.createObjectNode().put("name","海风").put("id","new").put("kind","group");
        var data=json.createObjectNode();
        data.putArray("entities").add(row);
        var sameName=new MemoryOrganizerMapper.Anchor(second.entityId(),"海风","group","",false,true);
        var anchors=List.of(sameName);
        var prior=EntityMention.resolve("me","海风的排练",data,anchors,List.of(),new java.util.HashMap<>(),first);
        assertEquals(first.entityId(),prior.getFirst().id());
        assertEquals(second.entityId(),EntityMention.resolve("me","海风的比赛",data,anchors,List.of(),
                new java.util.HashMap<>(),second).getFirst().id());
        assertNotEquals(first.entityId(),EntityMention.resolve("me","海风的排练",data,anchors,List.of()).getFirst().id());
        row.put("id",second.entityId().toString());
        assertEquals(first.entityId(),EntityMention.resolve("me","海风的演出",data,anchors,List.of(),
                new java.util.HashMap<>(),first).getFirst().id());
        row.put("namesake",true);
        assertEquals(second.entityId(),EntityMention.resolve("me","海风的演出",data,anchors,List.of(),
                new java.util.HashMap<>(),first).getFirst().id());
        row.remove("namesake");
        row.put("id","new").put("name","海风合唱团");
        assertEquals(first.entityId(),EntityMention.resolve("me","海风合唱团的演出",data,anchors,List.of(),
                new java.util.HashMap<>(),first).getFirst().id());
        row.put("kind","project");
        assertNotEquals(first.entityId(),EntityMention.resolve("me","海风合唱团项目",data,anchors,List.of(),
                new java.util.HashMap<>(),first).getFirst().id());
        row.put("id","origin").put("name","本群");
        assertEquals(first.entityId(),EntityMention.resolve("me","本群",data,anchors,List.of(),
                new java.util.HashMap<>(),first).getFirst().id());
        assertTrue(EntityMention.resolve("me","本群",data,anchors,List.of()).isEmpty());
    }

    @Test void aSourceAuthorReferenceCannotBeTransferredToAnotherName() {
        var json=new tools.jackson.databind.ObjectMapper();
        var author=new MemoryOrganizerMapper.Anchor(UUID.randomUUID(),"夏雨","person","",true,false);
        var proposal=json.readTree("""
                {"entities":[{"name":"夏雨","id":"%s"},{"name":"冬青","id":"%s"}]}
                """.formatted(author.id(),author.id()));
        var mentions=EntityMention.resolve("owner","夏雨推荐了冬青",proposal,List.of(author),List.of());
        assertEquals(1,mentions.size());
        assertEquals("夏雨",mentions.getFirst().label());
        assertEquals(author.id(),mentions.getFirst().id());
    }

    @Test void repeatedTitlesAndExplicitCorrectionsAreNotAutomaticallyRelinked() {
        var json=new tools.jackson.databind.ObjectMapper();
        var room=new MemoryOrganizerMapper.SourceGroup(UUID.randomUUID(),UUID.randomUUID(),"风铃","风铃","group");
        var row=json.createObjectNode().put("name","风铃").put("kind","group").put("id","new");
        var data=json.createObjectNode();
        data.putArray("entities").add(row);
        var first=EntityMention.resolve("me","风铃和风铃",data,List.of(),List.of(),new java.util.HashMap<>(),room);
        assertNotEquals(room.entityId(),first.getFirst().id());
        var prior=EntityMention.resolve("me","风铃",data,List.of(),List.of(),new java.util.HashMap<>(),room);
        row.put("id","split").put("from",room.entityId().toString());
        var split=EntityMention.resolve("me","风铃",data,List.of(),prior,new java.util.HashMap<>(),room);
        assertNotEquals(room.entityId(),split.getFirst().id());
        row.put("id","new");
        assertEquals(split,EntityMention.resolve("me","风铃",data,List.of(),split,new java.util.HashMap<>(),room));
        row.put("id","defer");
        assertTrue(EntityMention.resolve("me","风铃",data,List.of(),prior,new java.util.HashMap<>(),room).isEmpty());
    }

    @Test void aSharedNewSubjectIsScopedToOneReview() {
        var json=new tools.jackson.databind.ObjectMapper();
        var subjects=new java.util.HashMap<String,UUID>();
        var proposal=json.readTree("""
                {"entities":[{"name":"白榆","id":"new","key":"s1"}]}
                """);
        var first=EntityMention.resolve("owner","白榆在布展",proposal,List.of(),List.of(),subjects,null);
        var second=EntityMention.resolve("owner","白榆也管灯光",proposal,List.of(),List.of(),subjects,null);
        var another=EntityMention.resolve("owner","另一个白榆",proposal,List.of(),List.of());
        assertEquals(first.getFirst().id(),second.getFirst().id());
        assertNotEquals(first.getFirst().id(),another.getFirst().id());
    }

    @Test void splittingNamesakesDoesNotMoveTheirUnselectedSiblings() {
        UUID joint=UUID.randomUUID(), independent=UUID.randomUUID();
        var first=new Member(UUID.randomUUID(),1,joint,"First project","Workshop",null,null,null);
        var other=new Member(UUID.randomUUID(),1,joint,"Namesake","Workshop",null,null,null);
        var alias=new Member(UUID.randomUUID(),1,independent,"First project","Studio",null,null,null);
        var members=List.of(first,other,alias);
        assertNotEquals(joint,MemoryOrganizer.group(joint,members,List.of(first)));
        assertEquals(independent,MemoryOrganizer.group(joint,members,List.of(first,alias)));
        assertEquals(joint,MemoryOrganizer.group(joint,members,List.of(first,other,alias)));
        assertEquals(independent,MemoryOrganizer.group(independent,List.of(),List.of()));
    }

    @Test void typesAndNamesDoNotDefineIdentity() {
        var json=new tools.jackson.databind.ObjectMapper();
        var source="🎻小林把小林介绍给阿禾";
        UUID a=UUID.randomUUID(),b=UUID.randomUUID(),foreign=UUID.randomUUID();
        var candidates=List.of(new MemoryOrganizerMapper.Anchor(a,"林同学","student","",false,false),
                               new MemoryOrganizerMapper.Anchor(b,"小林","person","",false,false));
        var record=json.readTree("""
                {"entities":[{"name":"小林","occurrence":2,"kinds":["person","violinist"],"id":"%s"},
                    {"name":"小林","occurrence":1,"kind":"person","id":"%s"},{"name":"阿禾","id":"%s"},
                    {"name":"无出处","id":"new"}]}
                """.formatted(b,a,foreign));
        var result=EntityMention.resolve("me",source,record,candidates,List.of());
        assertEquals(2,result.size());
        assertEquals(2,result.getFirst().mention());
        assertEquals(a,result.getFirst().id());
        assertEquals(b,result.getLast().id());
        assertEquals(List.of("person","violinist"),result.getLast().kinds());
    }

    @Test void aMissingDecisionIsNotAnInvitationToCreateAProfile() {
        var json=new tools.jackson.databind.ObjectMapper();
        var record=json.readTree("""
                {"entities":[{"name":"甲"},{"name":"乙","id":"defer"},{"name":"丙","id":"new","kind":"owner"}]}
                """);
        var first=EntityMention.resolve("me","甲乙丙",record,List.of(),List.of());
        assertEquals(1,first.size());
        assertTrue(first.getFirst().kinds().isEmpty());
        var old=first.getFirst();
        var prior=List.of(old);
        var omitted=json.readTree("""
                {"entities":[{"self":"assistant"}]}
                """);
        assertTrue(EntityMention.resolve("me","甲乙丙",omitted,List.of(),prior).contains(old));
        var removed=json.readTree("""
                {"entities":[{"name":"丙","id":"defer"}]}
                """);
        assertTrue(EntityMention.resolve("me","甲乙丙",removed,List.of(),prior).isEmpty());
        assertEquals(first,EntityMention.resolve("me","甲乙丙",record,List.of(),prior));
        var fix=json.readTree("""
                {"entities":[{"name":"丙","id":"split","from":"%s"}]}
                """.formatted(old.id()));
        var split=EntityMention.resolve("me","甲乙丙",fix,List.of(),prior);
        assertNotEquals(first,split);
        assertEquals(split,EntityMention.resolve("me","甲乙丙",fix,List.of(),
                split));
    }
}
