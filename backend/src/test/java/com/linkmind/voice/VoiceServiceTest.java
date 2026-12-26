package com.linkmind.voice;

import com.linkmind.voice.VoiceService.Mode;
import com.linkmind.voice.VoiceService.Preference;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class VoiceServiceTest {
    @Test void signedDownloadsPreserveQueryAndRequireTrustedHttps() {
        String suffix = "://dashscope-result-sgp.oss-ap-southeast-1.aliyuncs.com/a%20b?Signature=a%2Bb%3D";
        assertEquals("https" + suffix, SpeechCloud.audioUrl("http" + suffix).toString());
        assertEquals("https" + suffix, SpeechCloud.audioUrl("https" + suffix).toString());
        for (String url : List.of("http://x.aliyuncs.com.example.org", "http://user@x.aliyuncs.com",
                "http://x.aliyuncs.com:8080", "ftp://x.aliyuncs.com")) {
            assertThrows(ResponseStatusException.class, () -> SpeechCloud.audioUrl(url));
        }
    }

    @Test void onlyCloudAudioAcceptsThePairedStreamingLengths() {
        var wave = new Wave(24000, new byte[]{1,2,3,4});
        var bytes = wave.bytes();
        var header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        header.putInt(4, 0x7fffffbf);
        assertThrows(IllegalArgumentException.class, () -> SpeechCloud.readAudio(bytes));
        header.putInt(40, 0x7fffff9b);
        assertThrows(IllegalArgumentException.class, () -> Wave.read(bytes));
        assertThrows(IllegalArgumentException.class, () -> SpeechCloud.readAudio(Arrays.copyOf(bytes,47)));
        assertArrayEquals(wave.bytes(), SpeechCloud.readAudio(bytes).bytes());
        assertArrayEquals(wave.bytes(), SpeechCloud.readAudio(wave.bytes()).bytes());
    }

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

    @Test void transcriptionRequiresCurrentSourceBothAtSubmissionAndOnReturn() {
        var requests=new java.util.ArrayList<Wave>();
        var current=new AtomicBoolean(false);
        var revokeDuringCall=new AtomicBoolean(false);
        var cloud=new SpeechCloud(new ObjectMapper(),"workspace","fixture") {
            @Override String transcribe(Wave recording) {
                requests.add(recording);
                if (revokeDuringCall.get()) current.set(false);
                return "合成转写";
            }
        };
        var service=new VoiceService(preferences(new java.util.ArrayList<>()),cloud,null);
        var audio=new Wave(16000,new byte[]{1,2,3,4}).bytes();
        assertThrows(ResponseStatusException.class,()->service.hear("fixture",audio,current::get));
        assertTrue(requests.isEmpty());
        current.set(true);
        revokeDuringCall.set(true);
        assertThrows(ResponseStatusException.class,()->service.hear("fixture",audio,current::get));
        assertEquals(1,requests.size());
        current.set(true);
        revokeDuringCall.set(false);
        assertEquals("合成转写",service.hear("fixture",audio,current::get));
        assertEquals(2,requests.size());
        assertArrayEquals(audio,requests.getLast().bytes());
    }

    @Test void singaporeCatalogBindsModelAndVoiceAcrossPreferencesAndSynthesis() {
        var json = new ObjectMapper();
        var requests = new java.util.ArrayList<JsonNode>();
        var cloud = new SpeechCloud(json,"workspace","test") {
            @Override JsonNode post(String path,Object body) {
                requests.add(json.valueToTree(body));
                throw unavailable();
            }
        };
        var service = new VoiceService(preferences(new java.util.ArrayList<>()),cloud,null);
        var sounds = service.settings("owner").sounds();
        assertEquals(88,sounds.stream().map(VoiceCatalog.Sound::id).distinct().count());
        assertEquals(84,sounds.stream().filter(s->s.model().equals("Flash")).count());
        assertEquals(4,sounds.stream().filter(s->s.model().equals("Plus")).count());
        assertEquals("longanhuan_v3.1",VoiceService.inherit(List.of(),null,null).voice());
        for (var s : sounds) {
            assertFalse(s.sample().isBlank());
            service.save("owner",new Preference("global",s.id(),Mode.MATCH,true));
            assertThrows(ResponseStatusException.class,()->service.render("owner",s.id(),s.sample()));
            var request = requests.removeFirst();
            assertEquals("qwen-audio-3.1-tts-"+s.model().toLowerCase(java.util.Locale.ROOT),request.path("model").asString());
            assertEquals(s.id().replace("plus:",""),request.at("/input/voice").asString());
        }
        assertThrows(ResponseStatusException.class,()->service.render("owner","plus:Emily_v3.1","Hello"));
        assertTrue(requests.isEmpty());
    }

    @Test void voiceDoesNotDuplicateItsScriptUnlessRequestedOrConfigured() {
        for (Mode preference : List.of(Mode.AUTO,Mode.MATCH,Mode.VOICE,Mode.TEXT))
            assertEquals(Mode.VOICE,VoiceReplyTool.delivery("VOICE","DEFAULT",preference));
        assertEquals(Mode.BOTH,VoiceReplyTool.delivery("VOICE","DEFAULT",Mode.BOTH));
        assertEquals(Mode.VOICE,VoiceReplyTool.delivery("VOICE","OMIT",Mode.BOTH));
        assertEquals(Mode.BOTH,VoiceReplyTool.delivery("VOICE","EXPLICITLY_REQUESTED",Mode.AUTO));
        assertEquals(Mode.TEXT,VoiceReplyTool.delivery("TEXT","DEFAULT",Mode.AUTO));
        assertNull(VoiceReplyTool.delivery("BOTH","DEFAULT",Mode.AUTO));
        assertNull(VoiceReplyTool.delivery("VOICE","",Mode.AUTO));
    }

    @Test void dialectCapabilitiesAndToneAreBoundToTheSelectedVoice() {
        var flash = VoiceCatalog.BUILTIN.getFirst().id();
        var clone = java.util.UUID.randomUUID().toString();
        assertEquals(8, SpeechStyle.dialects(flash).size());
        assertEquals(20, SpeechStyle.dialects(clone).size());
        assertFalse(new SpeechStyle("广东话","").valid("Emily_v3.1"));
        assertFalse(new SpeechStyle("不存在的方言","").valid(flash));
        assertFalse(new SpeechStyle("","x".repeat(81)).valid(flash));
        for (String voice : List.of(flash,"plus:"+flash,clone)) {
            SpeechStyle.dialects(voice).forEach((name,code)->{
                assertTrue(VoiceReplyTool.scriptGuidance(name).contains(name));
                var input = new java.util.HashMap<String,Object>();
                new SpeechStyle(name,"轻声").apply(input,voice);
                if (voice.equals(flash)) {
                    assertEquals(List.of(code),input.get("language_hints"));
                    assertEquals("轻声",input.get("instruction"));
                } else {
                    assertFalse(input.containsKey("language_hints"));
                    assertEquals("请讲"+name+"。轻声",input.get("instruction"));
                }
            });
        }
    }

    @Test void spokenReplyCarriesTurnStyleAcrossSegmentsButNotIntoTheNextTurn() {
        var json = new ObjectMapper();
        var requests = new java.util.ArrayList<JsonNode>();
        var cloud = new SpeechCloud(json,"workspace","test") {
            @Override JsonNode post(String path,Object body) {
                requests.add(json.valueToTree(body).path("input"));
                throw unavailable();
            }
        };
        var turn = java.util.UUID.randomUUID();
        var mapper = (VoiceMapper) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{VoiceMapper.class},(proxy,method,args)->switch(method.getName()) {
                    case "settings" -> List.of(new Preference("global",null,Mode.MATCH,true));
                    case "format" -> turn.equals(args[0]) ? java.util.Optional.of(
                            new VoiceService.Format(Mode.VOICE,true,false,"广东话","温柔")) : java.util.Optional.empty();
                    default -> throw new AssertionError(method);
                });
        var service = new VoiceService(mapper,cloud,null);
        var plan = service.plan("owner","web",null,turn,false);
        assertTrue(plan.spoken());
        for (var text : List.of("你今晚得唔得閒呀？","你今天晚上有空吗？")) {
            assertThrows(ResponseStatusException.class,()->service.render("owner",plan,text));
            var input = requests.removeFirst();
            assertEquals(text,input.path("text").asString());
            assertEquals("zh-yue",input.at("/language_hints/0").asString());
            assertEquals("温柔",input.path("instruction").asString());
        }
        var next = service.plan("owner","web",null,java.util.UUID.randomUUID(),false);
        assertFalse(next.spoken());
        assertEquals(SpeechStyle.DEFAULT,next.style());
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
