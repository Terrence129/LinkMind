package com.linkmind.conversation.assistant;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

record AssistantProfile(Long revision, String displayName, String avatar, String style, String instructions, Boolean introduced, boolean deleted,
                        boolean paused, long generation) {
    @org.apache.ibatis.annotations.AutomapConstructor
    AssistantProfile {}

    AssistantProfile(Long revision, String displayName, String avatar, String style, String instructions, Boolean introduced, boolean deleted) {
        this(revision,displayName,avatar,style,instructions,introduced,deleted,false,1);
    }
    static final AssistantProfile EMPTY = new AssistantProfile(0L, "", "", "", "", false, false);
    private static final String JPEG = "data:image/jpeg;base64,";

    AssistantProfile checked(AssistantProfile current) {
        if (revision == null || revision < 0 || introduced == null || displayName == null || avatar == null
                || style == null || instructions == null || displayName.length() > 32 || style.length() > 500
                || instructions.length() > 2000 || displayName.codePoints().anyMatch(Character::isISOControl)
                || style.indexOf(0) >= 0 || instructions.indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查助手名称、风格和长期指令");
        }
        return new AssistantProfile(revision, displayName.strip(), avatar.equals(current.avatar()) ? avatar : thumbnail(avatar),
                style.strip(), instructions.strip(), introduced, false);
    }

    // Only accept a bounded, square browser thumbnail. Discard metadata and never fetch a URL.
    private static String thumbnail(String value) {
        if (value.isEmpty()) return "";
        if (value.startsWith(JPEG) && value.length() <= 65536) {
            var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(
                    Base64.getDecoder().decode(value.substring(JPEG.length()))))) {
                reader.setInput(input, true, true);
                if (reader.getWidth(0) == 128 && reader.getHeight(0) == 128) {
                    var clean = new ByteArrayOutputStream();
                    if (ImageIO.write(reader.read(0), "jpeg", clean) && clean.size() <= 49000) {
                        return JPEG + Base64.getEncoder().encodeToString(clean.toByteArray());
                    }
                }
            } catch (IOException | IllegalArgumentException invalid) {
                // Malformed browser upload. Do not include any user-supplied bytes in the error.
            } finally {
                reader.dispose();
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请重新选择头像");
    }
}
