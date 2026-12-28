package com.linkmind.media;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MediaReaderTest {
    // Exercise the boundary with synthetic decoder output. No Docker or speech provider.
    private final MediaReader reader=new MediaReader(null,null);
    private final ObjectMapper json=new ObjectMapper();

    @Test void plainTextPaginatesWithoutDockerAndRejectsInvalidUtf8() {
        byte[] data=("\ufeff"+"一行\r\n".repeat(80)+"last").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var page=reader.read("fixture","md",data,0,false,false).evidence();
        assertEquals(81,page.path("total").asInt());
        assertEquals(80,page.path("nextOffset").asInt());
        assertTrue(page.path("text").asString().startsWith("一行\n"));
        var next=reader.read("fixture","txt",data,80,false,false).evidence();
        assertEquals("last",next.path("text").asString());
        assertFalse(next.has("nextOffset"));
        assertThrows(IllegalArgumentException.class,()->reader.read("fixture","csv",new byte[]{-1},0,false,false));
    }

    @Test void revokedBeforeReadingDoesNotStartTheDecoder() {
        var stale=assertThrows(ResponseStatusException.class,
                ()->reader.read("fixture","wav",new byte[]{1},0,false,true,()->false));
        assertEquals(HttpStatus.CONFLICT,stale.getStatusCode());
    }

    @Test void revokedDuringDecodingDiscardsFramesAndNeverConsumesTheAudio() {
        var decoded=json.createObjectNode().put("wav","AA==");
        decoded.putArray("images").add("frame");
        var stale=assertThrows(ResponseStatusException.class,
                ()->reader.decoded("fixture",decoded,true,true,()->false));
        assertEquals(HttpStatus.CONFLICT,stale.getStatusCode());
        assertTrue(decoded.has("wav"));
        assertTrue(decoded.has("images"));
    }

    @Test void authorizedVisualReadStillWorksWithTranscriptionDisabled() {
        var decoded=json.createObjectNode().put("wav","AA==");
        decoded.putArray("images").add("frame");
        var result=reader.decoded("fixture",decoded,true,false,()->true);
        assertEquals(List.of("frame"),result.images());
        assertEquals("NOT_TRANSCRIBED",result.evidence().path("audio").asString());
        assertFalse(result.evidence().has("wav"));
        assertFalse(result.evidence().has("images"));
    }
}
