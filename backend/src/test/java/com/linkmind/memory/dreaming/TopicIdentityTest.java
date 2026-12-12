package com.linkmind.memory.dreaming;

import com.linkmind.memory.dreaming.MemoryOrganizerMapper.Member;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TopicIdentityTest {
    @Test void splittingNamesakesDoesNotMoveTheirUnselectedSiblings() {
        UUID joint=UUID.randomUUID(), independent=UUID.randomUUID();
        var first=new Member(UUID.randomUUID(),1,joint,"First project","Workshop");
        var other=new Member(UUID.randomUUID(),1,joint,"Namesake","Workshop");
        var alias=new Member(UUID.randomUUID(),1,independent,"First project","Studio");
        var members=List.of(first,other,alias);
        assertNotEquals(joint,MemoryOrganizer.group(joint,members,List.of(first)));
        assertEquals(independent,MemoryOrganizer.group(joint,members,List.of(first,alias)));
        assertEquals(joint,MemoryOrganizer.group(joint,members,List.of(first,other,alias)));
        assertEquals(independent,MemoryOrganizer.group(independent,List.of(),List.of()));
    }
}
