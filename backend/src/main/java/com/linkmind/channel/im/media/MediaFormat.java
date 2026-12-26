package com.linkmind.channel.im.media;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

final class MediaFormat {
    private MediaFormat() {}

    // Inline only recognised file signatures. Client MIME is solely a hint for ambiguous containers.
    static String detect(byte[] header, String name, String mime) {
        String h = new String(header, StandardCharsets.ISO_8859_1);
        String lower = name.toLowerCase(Locale.ROOT);
        if (h.startsWith("\377\330\377")) return "image/jpeg";
        if (h.startsWith("\211PNG\r\n\032\n")) return "image/png";
        if (h.startsWith("GIF87a") || h.startsWith("GIF89a")) return "image/gif";
        if (h.startsWith("RIFF") && h.startsWith("WEBP", 8)) return "image/webp";
        if (h.startsWith("RIFF") && h.startsWith("WAVE", 8)) return "audio/wav";
        if (h.startsWith("OggS")) return "audio/ogg";
        if (h.startsWith("ID3") || (header.length > 1 && header[0] == -1 && (header[1] & 0xe0) == 0xe0)) return "audio/mpeg";
        boolean audio = mime != null && mime.startsWith("audio/");
        if (h.startsWith("\032\105\337\243") && h.contains("webm")) return audio ? "audio/webm" : "video/webm";
        if (h.startsWith("ftyp", 4)) {
            if (audio || h.startsWith("M4A ", 8) || lower.endsWith(".m4a")) return "audio/mp4";
            if (h.startsWith("qt  ", 8)) return "video/quicktime";
            return "video/mp4";
        }
        if (h.startsWith("%PDF-")) return "application/pdf";
        if (lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".csv")) return "text/plain";
        return "application/octet-stream";
    }

    static byte[] thumbnail(byte[] input) {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(input))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w < 1 || h < 1 || (long) w * h > 60000000 || Math.max(w, h) > 20000) return null;
                int step = Math.max(1, Math.max(w, h) / 640);
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(step, step, 0, 0);
                var source = reader.read(0, params);
                double scale = Math.min(1, 480.0 / Math.max(w, h));
                var preview = new BufferedImage(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)),
                        BufferedImage.TYPE_INT_RGB);
                var g = preview.createGraphics();
                try {
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.drawImage(source, 0, 0, preview.getWidth(), preview.getHeight(), Color.WHITE, null);
                } finally {
                    g.dispose();
                }
                var out = new ByteArrayOutputStream();
                if (ImageIO.write(preview, "jpg", out)) return out.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (RuntimeException | IOException badPreview) {
            // A failed preview must not corrupt or replace the original.
        }
        return null;
    }
}
