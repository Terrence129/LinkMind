package com.linkmind.media;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

class ImageCreationTest {
    @Test void qualityIsValidatedAndSentForBothOperations() throws Exception {
        var pictures=new ImageCreation(new ObjectMapper(),"test","","gpt-image-2.5-flare");
        for (boolean edit:new boolean[]{false,true}) {
            var request=pictures.request("draw",edit?"data:image/jpeg;base64,AQID":null,"low");
            assertTrue(request.uri().getPath().endsWith(edit?"/edits":"/generations"));
            var bytes=new java.io.ByteArrayOutputStream();
            request.bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
                public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
                public void onNext(java.nio.ByteBuffer b) { while (b.hasRemaining()) bytes.write(b.get()); }
                public void onError(Throwable t) { fail(t); }
                public void onComplete() {}
            });
            assertTrue(bytes.toString(java.nio.charset.StandardCharsets.UTF_8).contains(edit?
                    "name=\"quality\"\r\n\r\nlow":"\"quality\":\"low\""));
        }
        assertThrows(IllegalArgumentException.class,()->pictures.request("draw",null,"invalid"));
    }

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
