package com.linkmind.media;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.nio.charset.StandardCharsets;

@Component
final class ImageCreation {
    private final ObjectMapper json;
    private final String key,model;
    ImageCreation(ObjectMapper json,@Value("${LINKMIND_IMAGE_KEY:}") String key,
                  @Value("${OPENAI_API_KEY:}") String openaiKey,
                  @Value("${LINKMIND_IMAGE_MODEL:}") String model) {
        this.json=json;
        this.key=selectKey(key,openaiKey);
        this.model=model;
    }
    static String selectKey(String dedicated,String shared) {
        return (dedicated.isBlank() ? shared : dedicated).strip();
    }

    boolean enabled() { return !key.isBlank() && !model.isBlank(); }

    byte[] create(String prompt,String source) {
        if (!enabled() || prompt.isBlank() || prompt.length()>8000) throw new IllegalArgumentException();
        String endpoint=source==null?"generations":"edits";
        var request=HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/images/"+endpoint))
                .header("Authorization","Bearer "+key).timeout(Duration.ofSeconds(120));
        if (source==null) {
            request.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(
                    json.writeValueAsBytes(Map.of("model",model,"prompt",prompt,"output_format","png"))));
        } else {
            String b=UUID.randomUUID().toString();
            var parts=new java.io.ByteArrayOutputStream();
            Map.of("model",model,"prompt",prompt,"output_format","png").forEach((k,v)->parts.writeBytes(
                    ("--"+b+"\r\nContent-Disposition: form-data; name=\""+k+"\"\r\n\r\n"+v+"\r\n").getBytes(StandardCharsets.UTF_8)));
            parts.writeBytes(("--"+b+"\r\nContent-Disposition: form-data; name=\"image\"; filename=\"source.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            parts.writeBytes(Base64.getDecoder().decode(source.substring(source.indexOf(',')+1)));
            parts.writeBytes(("\r\n--"+b+"--\r\n").getBytes(StandardCharsets.UTF_8));
            request.header("Content-Type","multipart/form-data; boundary="+b).POST(HttpRequest.BodyPublishers.ofByteArray(parts.toByteArray()));
        }
        try (var client=HttpClient.newHttpClient()) {
            var response=client.send(request.build(),HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode()!=200) throw new IllegalStateException();
            return Base64.getDecoder().decode(json.readTree(response.body()).path("data").path(0).path("b64_json").asString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }
}
