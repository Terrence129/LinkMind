package com.linkmind.conversation.turn;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IndependentReplyTest {
    @Test void requiresEntireInputAndOutputToBeVerifiable() {
        assertTrue(IndependentReply.reproducible("13 × 17？","221"));
        assertTrue(IndependentReply.reproducible("7.2/3","2.4"));
        assertTrue(IndependentReply.reproducible("visible text","visible text"));
        assertTrue(IndependentReply.reproducible("one two three","one\ntwo three"));
        assertFalse(IndependentReply.reproducible("one two three","one three"));
        assertFalse(IndependentReply.reproducible("one two","two one"));
        assertFalse(IndependentReply.reproducible("13 × 17","221 at the private venue"));
        assertFalse(IndependentReply.reproducible("13 × 17","222"));
        assertFalse(IndependentReply.reproducible("my invoice 13 × 17","221"));
        assertFalse(IndependentReply.reproducible("1/0","0"));
        assertFalse(IndependentReply.reproducible("1/3","0.333"));
    }
}
