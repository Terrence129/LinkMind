package com.linkmind.media;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class ImageCreationTest {
    @Test void imageKeyOverridesSharedKeyAndModelIsStillRequired() {
        var json=new ObjectMapper();
        var shared=new ImageCreation(json,"  ","shared","model");
        assertTrue(shared.enabled());
        assertEquals("shared",ImageCreation.selectKey("  ","shared"));
        assertEquals("dedicated",ImageCreation.selectKey("dedicated","shared"));
        assertFalse(new ImageCreation(json,"","","model").enabled());
        assertFalse(new ImageCreation(json,"","shared","").enabled());
    }
}
