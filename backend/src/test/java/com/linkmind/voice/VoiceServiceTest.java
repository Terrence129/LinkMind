package com.linkmind.voice;

import com.linkmind.voice.VoiceService.Mode;
import com.linkmind.voice.VoiceService.Preference;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VoiceServiceTest {
    @Test void voiceAndModeInheritIndependentlyAndCannotEnableThemselves() {
        var all=List.of(new Preference("room",null,Mode.TEXT,true),
                new Preference("global","mine",Mode.MATCH,true),
                new Preference("connection","other",null,false));
        assertEquals(new VoiceService.Choice("other",Mode.TEXT,true),VoiceService.inherit(all,"connection","room"));
        assertEquals(new VoiceService.Choice("other",Mode.MATCH,true),VoiceService.inherit(all,"connection","another"));
        assertEquals(new VoiceService.Choice("mine",Mode.MATCH,true),VoiceService.inherit(all,"web",null));
        assertFalse(VoiceService.inherit(List.of(all.getFirst()),"connection","room").enabled());
    }

    private VoiceMapper preferences(List<String> writes) {
        return (VoiceMapper) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{VoiceMapper.class},(proxy,method,arguments)-> switch (method.getName()) {
                    case "scopes" -> List.of(new VoiceMapper.Option("global","全部入口",null));
                    case "settings" -> List.of(new Preference("global","deleted",Mode.MATCH,true));
                    case "profiles" -> List.of();
                    case "save","start","rejected" -> { writes.add(method.getName()); yield null; }
                    default -> throw new AssertionError(method);
                });
    }

    @Test void unavailableVoiceDoesNotPreventRevokingCloudAccess() {
        var writes=new java.util.ArrayList<String>();
        var service=new VoiceService(preferences(writes),new SpeechCloud(new ObjectMapper(),"workspace","test"),null);
        service.save("owner",new Preference("global","deleted",Mode.MATCH,false));
        assertThrows(ResponseStatusException.class,()->service.save("owner",new Preference("global","foreign",Mode.TEXT,true)));
        assertEquals(List.of("save"),writes);
    }

    @Test void failedEnrollmentKeepsOnlyUncertainRequestsForRecovery() {
        var writes=new java.util.ArrayList<String>();
        var cloud=new SpeechCloud(new ObjectMapper(),"workspace","test") {
            private int attempts;
            @Override String create(Wave sample,String prefix) {
                if (++attempts==1) throw unavailable();
                throw new Rejected(org.springframework.http.HttpStatus.BAD_GATEWAY,"rejected");
            }
        };
        var service=new VoiceService(preferences(writes),cloud,null);
        var sample=new Wave(16000,new byte[16000*2*4]);
        assertThrows(ResponseStatusException.class,()->service.create("owner","sample",sample,true));
        assertEquals(List.of("start"),writes);
        assertThrows(SpeechCloud.Rejected.class,()->service.create("owner","sample",sample,true));
        assertEquals(List.of("start","start","rejected"),writes);
    }

    @Test void wavRejectsTruncationAndKeepsCompleteSampleSequence() {
        var first=new Wave(16000,new byte[]{4,5,6,7});
        var second=new Wave(16000,new byte[]{8,9});
        assertArrayEquals(new byte[]{4,5,6,7,8,9},Wave.read(Wave.join(List.of(first,second)).bytes()).pcm());
        assertThrows(IllegalArgumentException.class,()->Wave.read(Arrays.copyOf(first.bytes(),46)));
        assertThrows(IllegalArgumentException.class,()->Wave.join(List.of(first,new Wave(24000,second.pcm()))));
        assertThrows(IllegalArgumentException.class,()->Wave.read(new byte[0]));
    }

    @Test void longReadbackDoesNotLoseTextOrCutASurrogatePair() {
        String text="周六改到周日。".repeat(200)+"x".repeat(499)+"🎶"+"y".repeat(550);
        var sections=VoiceService.sections(text,500);
        assertEquals(text,String.join("",sections));
        assertTrue(sections.stream().allMatch(s->s.length()<=500 && !Character.isLowSurrogate(s.charAt(0))));
    }

    @Test void cloudUsesOnlyAudioForTranscriptionAndPinsEnrollmentToSynthesisModel() {
        var json=new ObjectMapper();
        var sample=new Wave(16000,new byte[16000*2*4]);
        var service=new SpeechCloud(json,"workspace","test") {
            @Override JsonNode post(String path,Object body) {
                var data=json.valueToTree(body);
                if (path.contains("multimodal-generation")) {
                    var audio=data.at("/input/messages/0/content/0/input_audio/data").asString();
                    assertTrue(audio.startsWith("data:audio/wav;base64,UklGR"));
                    assertEquals(1,data.at("/input/messages").size());
                    return json.createObjectNode().put("text","周日");
                }
                if ("create_voice".equals(data.at("/input/action").asString(""))) {
                    assertEquals(TTS,data.at("/input/target_model").asString());
                    assertTrue(data.at("/input/audio").asString().startsWith("data:audio/wav;base64,"));
                    return json.createObjectNode().put("voice_id","remote");
                }
                if ("query_voice".equals(data.at("/input/action").asString("")))
                    return json.createObjectNode().put("status","OK").put("target_model","another-model");
                return json.readTree("{\"audio\":{\"url\":\"https://invalid.example/audio.wav\"}}");
            }
        };
        assertEquals("周日",service.transcribe(sample));
        assertEquals("remote",service.create(sample,"sample"));
        assertThrows(ResponseStatusException.class,()->service.status("remote"));
        assertThrows(ResponseStatusException.class,()->service.speak("早上好","test"));
        assertFalse(new SpeechCloud(json,"foo.bar","ignored").configured());
    }
}
