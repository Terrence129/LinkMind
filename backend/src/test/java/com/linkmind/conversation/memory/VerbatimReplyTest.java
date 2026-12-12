package com.linkmind.conversation.memory;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VerbatimReplyTest {
    @Test void preservesEveryCharacterWithinTheChosenBoundaries() {
        String exact="  《春》\n第二行：“留住标点”。 ";
        assertEquals(exact,VerbatimReply.extract("正文【"+exact+"】结束","","正文【","】结束").orElseThrow());
        assertEquals(exact,VerbatimReply.extract(exact,exact,"","").orElseThrow());
        assertEquals(exact,VerbatimReply.extract("正文【"+exact+"】结束",exact,"文【","】").orElseThrow());
        assertTrue(VerbatimReply.extract("正文【"+exact+"】结束","【"+exact+"】","文【","】").isEmpty());
    }

    @Test void missingRepeatedOrEmptySpansDoNotPickAnArbitraryOccurrence() {
        assertTrue(VerbatimReply.extract("A【甲】B【乙】","","【","】").isEmpty());
        assertTrue(VerbatimReply.extract("整条指令","","","").isEmpty());
        assertTrue(VerbatimReply.extract("A【甲】","","A【","不存在").isEmpty());
        assertTrue(VerbatimReply.extract("A【】","","【","】").isEmpty());
        assertTrue(VerbatimReply.extract("A【甲】乙】","","【","】").isEmpty());
    }
}
