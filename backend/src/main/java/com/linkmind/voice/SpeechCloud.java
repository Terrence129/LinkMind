package com.linkmind.voice;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Model Studio, Singapore. Never send service credentials to the signed media URL. */
@Component
class SpeechCloud {
    static final String TTS = "qwen-audio-3.1-tts-flash";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper json;
    final String workspace;
    private final String key;

    SpeechCloud(ObjectMapper json, @Value("${linkmind.voice.workspace}") String workspace,
                @Value("${linkmind.voice.key}") String key) {
        this.json = json;
        this.workspace = workspace.strip();
        this.key = key.strip();
    }

    boolean configured() {
        return workspace.matches("[A-Za-z0-9][A-Za-z0-9-]{0,62}") && !key.isEmpty();
    }

    static URI audioUrl(String signedUrl) {
        // Preserve the signature and never download over plain HTTP.
        var url = URI.create(signedUrl.startsWith("http://") ? "https" + signedUrl.substring(4) : signedUrl);
        if (!"https".equals(url.getScheme()) || url.getHost() == null || url.getRawUserInfo() != null
                || url.getPort() != -1 || !url.getHost().endsWith(".aliyuncs.com")) throw unavailable();
        return url;
    }

    static Wave readAudio(byte[] bytes) {
        // DashScope can leave streaming size markers in a completed 44-byte-header WAV.
        var header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        if (bytes.length >= 44 && header.getInt(4) == 0x7fffffbf
                && header.getInt(12) == 0x20746d66 && header.getInt(16) == 16
                && header.getInt(36) == 0x61746164 && header.getInt(40) == 0x7fffff9b) {
            header.putInt(4, bytes.length - 8);
            header.putInt(40, bytes.length - 44);
        }
        return Wave.read(bytes);
    }

    String transcribe(Wave recording) {
        if (recording.seconds() > 300 || recording.pcm().length + 44 > Wave.MAX_BYTES) throw invalid("录音过长，请分段录制");
        var audio = Map.of("type","input_audio","input_audio",Map.of("data",data(recording)));
        var input = Map.of("messages",List.of(Map.of("role","user","content",List.of(audio))));
        var request = Map.of("model","qwen-audio-3.1-asr-flash","input",input,
                "parameters",Map.of("format","wav","sample_rate",String.valueOf(recording.rate())));
        var result = post("aigc/multimodal-generation/generation", request);
        String text = result.path("text").asString("").strip();
        if (text.isBlank()) throw invalid("没有听清，请重录或改用文字");
        if (text.length()>20000 || text.indexOf(0)>=0) throw invalid("转写内容过长或格式异常");
        return text;
    }

    Wave speak(String text, String voice) {
        return speak(text, voice, SpeechStyle.DEFAULT);
    }

    Wave speak(String text, String voice, SpeechStyle style) {
        boolean plus = voice.startsWith("plus:");
        String model = plus ? "qwen-audio-3.1-tts-plus" : TTS;
        String preset = plus ? voice.substring("plus:".length()) : voice;
        var input = new java.util.HashMap<String,Object>(Map.of("text",text,"voice",preset,"format","wav","sample_rate",24000));
        style.apply(input,voice);
        var audio = post("audio/tts/SpeechSynthesizer",Map.of("model",model,"input",input)).path("audio");
        try {
            var url = audioUrl(audio.path("url").asString(""));
            return readAudio(fetch(HttpRequest.newBuilder(url).GET(), 24_000_000));
        } catch (IllegalArgumentException invalid) {
            throw unavailable();
        }
    }

    String create(Wave sample, String prefix) {
        if (sample.rate()<16000 || sample.seconds()<3 || sample.seconds()>60) throw invalid("请提供 3–60 秒、至少 16 kHz 的录音");
        String id = manage(Map.of("action","create_voice","target_model",TTS,"audio",data(sample),
                "prefix",prefix)).path("voice_id").asString("");
        if (id.isBlank()) throw unavailable();
        return id;
    }

    String status(String id) {
        var result = manage(Map.of("action","query_voice","voice_id",id));
        if (!TTS.equals(result.path("target_model").asString(TTS)) || !id.equals(result.path("voice_id").asString(id)))
            throw unavailable();
        return switch (result.path("status").asString("")) {
            case "OK" -> "OK";
            case "DEPLOYING" -> "DEPLOYING";
            case "UNDEPLOYED" -> "UNDEPLOYED";
            default -> throw unavailable();
        };
    }

    void delete(String id) {
        manage(Map.of("action","delete_voice","voice_id",id));
    }

    String find(String prefix) {
        var list = manage(Map.of("action","list_voice","prefix",prefix)).path("voice_list");
        if (!list.isArray() || list.size()!=1) return null;
        var first = list.get(0);
        String id = first.path("voice_id").asString("");
        return id.startsWith(TTS+"-"+prefix+"-") ? id : null;
    }

    private JsonNode manage(Map<String,String> input) {
        return post("audio/tts/customization",Map.of("model","voice-enrollment","input",input));
    }

    private static String data(Wave recording) {
        return "data:audio/wav;base64," + Base64.getEncoder().encodeToString(recording.bytes());
    }

    JsonNode post(String path, Object body) {
        if (!configured()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"请先在服务端配置百炼语音服务");
        URI uri = URI.create("https://"+workspace+".ap-southeast-1.maas.aliyuncs.com/api/v1/services/"+path);
        var request = HttpRequest.newBuilder(uri).header("Authorization","Bearer "+key)
                .header("Content-Type","application/json").header("X-DashScope-SSE","disable")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        try {
            var output = json.readTree(fetch(request,2_000_000)).path("output");
            if (!output.isObject()) throw unavailable();
            return output;
        } catch (tools.jackson.core.JacksonException invalid) {
            throw unavailable();
        }
    }

    private byte[] fetch(HttpRequest.Builder request, int max) {
        try {
            var response = client.send(request.timeout(Duration.ofSeconds(65)).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                int status=response.statusCode();
                if (status!=200) {
                    if ("POST".equals(response.request().method())) {
                        switch (status) {
                            case 400, 413, 422 -> throw new Rejected(HttpStatus.UNPROCESSABLE_ENTITY,"百炼未接受请求，请检查录音、文本和音色");
                            case 401, 403 -> throw new Rejected(HttpStatus.BAD_GATEWAY,"百炼鉴权失败，请核对新加坡工作空间、API Key、模型权限和余额");
                            case 429 -> throw new Rejected(HttpStatus.TOO_MANY_REQUESTS,"百炼限流或额度不足，请检查用量或稍后重试");
                        }
                    }
                    throw unavailable();
                }
                var bytes = input.readNBytes(max+1);
                if (bytes.length==0 || bytes.length>max) throw unavailable();
                return bytes;
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException failure) {
            throw unavailable();
        }
    }

    /** A definitive rejection is different from losing the create_voice response. */
    static final class Rejected extends ResponseStatusException {
        Rejected(HttpStatus status,String message) { super(status,message); }
    }

    static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY,"语音服务暂不可用，请核对服务配置或稍后重试");
    }

    static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,message);
    }
}
