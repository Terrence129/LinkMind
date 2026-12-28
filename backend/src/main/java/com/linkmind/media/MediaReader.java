package com.linkmind.media;

import com.linkmind.voice.VoiceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import tools.jackson.databind.node.JsonNodeFactory;
import java.util.function.BooleanSupplier;

@Component
public record MediaReader(MediaWorker worker, VoiceService voices) {
    public static final Set<String> IMAGES=Set.of("png","jpeg","jpg","gif","webp");
    public static final Set<String> TYPES=Set.of("png","jpeg","jpg","gif","webp","pdf","docx","xlsx","pptx",
            "txt","md","csv","silk","ogg","wav","mp3","m4a","mp4","mov","webm");
    public record Result(ObjectNode evidence,List<String> images) {}

    /** Private to one turn. Callers resolve the authorized source again on every model step. */
    public static final class Current {
        private Object source;
        private Result material;

        public Result read(Object authorizedSource, java.util.function.Supplier<Result> load) {
            if (!authorizedSource.equals(source)) {
                material=load.get();
                source=authorizedSource;
            }
            return material;
        }
    }

    private static final Set<String> TEXT=Set.of("txt","md","csv");
    private static final Set<String> LOCAL_IMAGES=Set.of("png","jpeg","jpg","gif");

    public boolean available(String kind) {
        return TEXT.contains(kind) || LOCAL_IMAGES.contains(kind) || worker.available();
    }

    public Result read(String owner,String kind,byte[] data,int offset,boolean vision,boolean transcribe) {
        return read(owner,kind,data,offset,vision,transcribe,()->true);
    }

    public Result read(String owner,String kind,byte[] data,int offset,boolean vision,boolean transcribe,
                       BooleanSupplier current) {
        if (!TYPES.contains(kind) || offset<0 || offset>1000000 || data.length>25*1024*1024) throw new IllegalArgumentException();
        requireCurrent(current);
        if (TEXT.contains(kind)) return decoded(owner,text(data,offset),vision,transcribe,current);
        // Keep the sandbox's EXIF-aware decoder when available. Without Docker, use the
        // same bounded first-frame decoder as IM thumbnails, never the original bytes.
        if (LOCAL_IMAGES.contains(kind) && !worker.available()) {
            var mime=MediaFormat.detect(data,"","");
            if (!Set.of("image/png","image/jpeg","image/gif").contains(mime)) throw new IllegalArgumentException();
            byte[] jpeg=MediaFormat.jpeg(data,1440,18_000_000);
            if (jpeg==null) throw new IllegalArgumentException();
            var frame=JsonNodeFactory.instance.objectNode().put("coverage","First frame");
            frame.putArray("images").add("data:image/jpeg;base64,"+Base64.getEncoder().encodeToString(jpeg));
            return decoded(owner,frame,vision,transcribe,current);
        }
        var result=(ObjectNode)worker.run(Map.of("data",Base64.getEncoder().encodeToString(data),"kind",kind,"offset",offset));
        return decoded(owner,result,vision,transcribe,current);
    }

    // Plain UTF-8 needs neither a container nor a base64 copy. Bound the returned window.
    private static ObjectNode text(byte[] data,int offset) {
        try (var lines=new BufferedReader(new InputStreamReader(new ByteArrayInputStream(data),StandardCharsets.UTF_8.newDecoder()))) {
            var page=JsonNodeFactory.instance.objectNode().put("first",offset+1).put("coverage","UTF-8 text");
            var text=new StringBuilder();
            int total=0, next=offset;
            for (String line;(line=lines.readLine())!=null;) {
                if (total++!=next || next-offset>=80) continue;
                if (next>offset && text.length()+1+line.length()>8000) continue;
                if (total==1 && line.startsWith("\ufeff")) line=line.substring(1);
                if (next>offset) text.append('\n');
                int end=Math.min(line.length(),8000);
                if (end<line.length()) {
                    if (end>0 && Character.isHighSurrogate(line.charAt(end-1))) end--;
                    page.put("truncated",true);
                }
                text.append(line,0,end);
                next++;
            }
            if (next<total) page.put("nextOffset",next);
            return page.put("text",text.toString()).put("total",total);
        } catch (IOException invalid) { throw new IllegalArgumentException(invalid); }
    }

    // Local decoding can outlive a recall, a grant, or the audience selected by the sender.
    Result decoded(String owner,ObjectNode result,boolean vision,boolean transcribe,BooleanSupplier current) {
        requireCurrent(current);
        var images=new ArrayList<String>();
        for (var image:result.path("images")) {
            if (vision) images.add(image.asString());
            else result.put("visual","MODEL_DOES_NOT_SUPPORT_IMAGES");
        }
        result.remove("images");
        if (result.has("wav")) {
            var wav=result.remove("wav").asString();
            try {
                if (transcribe && voices.enabled(owner)) result.put("transcript",voices.hear(owner,Base64.getDecoder().decode(wav),current));
                else result.put("audio","NOT_TRANSCRIBED");
            } catch (RuntimeException e) { result.put("audio","TRANSCRIPTION_FAILED"); }
            // A provider failure can be reported as unavailable, but revoked material must be discarded.
            requireCurrent(current);
        }
        result.put("imagesProvided",images.size());
        return new Result(result,List.copyOf(images));
    }

    private static void requireCurrent(BooleanSupplier current) {
        if (!current.getAsBoolean()) throw new ResponseStatusException(HttpStatus.CONFLICT,"媒体读取授权已变化");
    }
}
