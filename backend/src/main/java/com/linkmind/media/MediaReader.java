package com.linkmind.media;

import com.linkmind.voice.VoiceService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.function.BooleanSupplier;

@Component
public record MediaReader(MediaWorker worker, VoiceService voices) {
    public static final Set<String> IMAGES=Set.of("png","jpeg","jpg","gif","webp");
    public static final Set<String> TYPES=Set.of("png","jpeg","jpg","gif","webp","pdf","docx","xlsx","pptx",
            "txt","md","csv","ogg","wav","mp3","m4a","mp4","mov","webm");
    public record Result(ObjectNode evidence,List<String> images) {}

    public Result read(String owner,String kind,byte[] data,int offset,boolean vision,boolean transcribe) {
        return read(owner,kind,data,offset,vision,transcribe,()->true);
    }

    public Result read(String owner,String kind,byte[] data,int offset,boolean vision,boolean transcribe,
                       BooleanSupplier current) {
        if (!TYPES.contains(kind) || offset<0 || offset>1000000 || data.length>25*1024*1024) throw new IllegalArgumentException();
        requireCurrent(current);
        var result=(ObjectNode)worker.run(Map.of("data",Base64.getEncoder().encodeToString(data),"kind",kind,"offset",offset));
        return decoded(owner,result,vision,transcribe,current);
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
