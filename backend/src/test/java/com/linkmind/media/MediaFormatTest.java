package com.linkmind.media;

import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class MediaFormatTest {
    @Test void onlyKnownSignaturesCanRenderInline() {
        assertEquals("application/octet-stream", detect("<svg onload='x'>", "picture.png", "image/png"));
        assertEquals("application/octet-stream", detect("<html>", "form.html", "text/html"));
        assertEquals("audio/wav", detect("RIFFabcdWAVEfmt ", "voice.wav", "audio/wav"));
        assertEquals("video/mp4", detect("abcdftypisom", "movie.mp4", "application/octet-stream"));
        assertEquals("audio/webm", detect("\032\105\337\243abcdwebm", "voice.webm", "audio/webm"));
        assertEquals("image/webp", detect("RIFFabcdWEBP", "photo.webp", "image/webp"));
        assertEquals("application/pdf", detect("%PDF-1.5", "doc.pdf", "application/pdf"));
        assertNull(MediaFormat.thumbnail("broken".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test void previewIsBoundedAndPreservesRatio() throws Exception {
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1440, 960, BufferedImage.TYPE_INT_RGB), "png", buffer);
        var image = ImageIO.read(new ByteArrayInputStream(MediaFormat.thumbnail(buffer.toByteArray())));
        assertEquals(480, image.getWidth());
        assertEquals(320, image.getHeight());
    }

    @Test void boundedLocalVisionPreviewRejectsSpoofsAndOversizedInputs() throws Exception {
        var buffer = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB), "png", buffer);
        byte[] data=buffer.toByteArray();
        assertNull(MediaFormat.jpeg(data,1440,1920*1080-1));
        var frame=ImageIO.read(new ByteArrayInputStream(MediaFormat.jpeg(data,1440,18_000_000)));
        assertEquals(1440,frame.getWidth());
        assertEquals(810,frame.getHeight());
        assertNull(MediaFormat.jpeg("not an image".getBytes(StandardCharsets.UTF_8),1440,18_000_000));
        assertEquals("silk",MediaFormat.kind("\002#!SILK_V3".getBytes(StandardCharsets.US_ASCII),"voice","audio/"));
    }

    private String detect(String payload, String name, String mime) {
        return MediaFormat.detect(payload.getBytes(StandardCharsets.ISO_8859_1), name, mime);
    }
}
