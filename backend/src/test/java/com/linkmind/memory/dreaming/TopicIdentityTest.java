package com.linkmind.memory.dreaming;

import com.linkmind.memory.dreaming.MemoryOrganizerMapper.Member;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TopicIdentityTest {
    @Test void splittingNamesakesDoesNotMoveTheirUnselectedSiblings() {
        UUID joint=UUID.randomUUID(), independent=UUID.randomUUID();
        var first=new Member(UUID.randomUUID(),1,joint,"First project","Workshop",null);
        var other=new Member(UUID.randomUUID(),1,joint,"Namesake","Workshop",null);
        var alias=new Member(UUID.randomUUID(),1,independent,"First project","Studio",null);
        var members=List.of(first,other,alias);
        assertNotEquals(joint,MemoryOrganizer.group(joint,members,List.of(first)));
        assertEquals(independent,MemoryOrganizer.group(joint,members,List.of(first,alias)));
        assertEquals(joint,MemoryOrganizer.group(joint,members,List.of(first,other,alias)));
        assertEquals(independent,MemoryOrganizer.group(independent,List.of(),List.of()));
    }

    @Test void typesAndNamesDoNotDefineIdentity() {
        var json=new tools.jackson.databind.ObjectMapper();
        var source="🎻小林把小林介绍给阿禾";
        var record=json.readTree("""
                {"entities":[{"name":"小林","occurrence":2,"kinds":["person","violinist"]},
                    {"name":"小林","occurrence":1,"kind":"person"},{"name":"阿禾","kind":"owner"},
                    {"name":"无出处","kind":"person"}]}
                """);
        UUID a=UUID.randomUUID(),b=UUID.randomUUID(),foreign=UUID.randomUUID();
        var candidates=List.of(new MemoryOrganizerMapper.Anchor(a,"林同学","student",""),
                               new MemoryOrganizerMapper.Anchor(b,"小林","person",""));
        var matches=json.readTree("""
                [{"name":"小林","occurrence":1,"id":"%s"},{"name":"小林","occurrence":2,"id":"%s"},
                 {"name":"阿禾","id":"%s"}]
                """.formatted(a,b,foreign));
        var result=EntityMention.resolve("me",source,record,matches,candidates,List.of());
        assertEquals(3,result.size());
        assertEquals(2,result.getFirst().mention());
        assertEquals(a,result.getFirst().id());
        assertEquals(b,result.get(1).id());
        assertEquals(List.of("person","violinist"),result.get(1).kinds());
        assertNotEquals(foreign,result.getLast().id());
        assertTrue(result.getLast().kinds().isEmpty());
        var previous=result.stream().map(x->new MemoryOrganizerMapper.Existing(x.mention(),x.id())).toList();
        assertEquals(result,EntityMention.resolve("me",source,record,json.createArrayNode(),List.of(),previous));
        var split=EntityMention.resolve("me",source,record,json.readTree("""
                [{"name":"小林","occurrence":2,"id":"new"}]
                """),candidates,previous);
        assertEquals(result.getFirst(),split.getFirst());
        assertNotEquals(b,split.get(1).id());
        assertEquals(result.getLast(),split.getLast());
    }
}
