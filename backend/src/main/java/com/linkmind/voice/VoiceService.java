package com.linkmind.voice;

import com.linkmind.conversation.ConversationSchema;
import com.linkmind.voice.VoiceCatalog.Sound;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.text.BreakIterator;
import java.util.*;
import java.util.function.BooleanSupplier;

import static com.linkmind.voice.SpeechCloud.invalid;
import static com.linkmind.voice.VoiceCatalog.BUILTIN;

@Service
public class VoiceService {
    public enum Mode { TEXT, MATCH, VOICE, BOTH, AUTO }
    public record Preference(String scope,String voice,Mode mode,boolean enabled) {}
    public record Choice(String voice,Mode mode,boolean enabled) {}
    record Settings(boolean configured,List<Sound> sounds,List<VoiceMapper.Option> scopes,List<Preference> preferences) {}
    private final VoiceMapper mapper;
    private final SpeechCloud cloud;
    private final ConversationSchema schema;

    VoiceService(VoiceMapper mapper,SpeechCloud cloud,ConversationSchema schema) {
        this.mapper=mapper;
        this.cloud=cloud;
        this.schema=schema;
    }

    Settings settings(String owner) {
        var sounds = new ArrayList<>(BUILTIN);
        for (var p : mapper.profiles(owner)) {
            sounds.add(new Sound(p.id().toString(),p.name(),p.workspace().equals(cloud.workspace) ? p.status() : "UNAVAILABLE",true,"Flash","我的声音","","你好，我是你的助手。今天有什么安排？"));
        }
        return new Settings(cloud.configured(),sounds,mapper.scopes(owner),mapper.settings(owner));
    }

    void save(String owner, Preference preference) {
        if (preference.scope()==null || mapper.scopes(owner).stream().noneMatch(o->o.scope().equals(preference.scope())))
            throw missing();
        if ("global".equals(preference.scope()) && preference.enabled() && !cloud.configured())
            throw SpeechCloud.unavailable();
        // An unavailable selection must not prevent switching off cloud access or changing the reply mode.
        if (preference.voice()!=null && mapper.settings(owner).stream().noneMatch(p ->
                p.scope().equals(preference.scope()) && preference.voice().equals(p.voice()))) {
            resolve(owner,preference.voice());
        }
        mapper.save(owner,preference);
    }

    static Choice inherit(List<Preference> settings,String parent,String room) {
        String voice = BUILTIN.getFirst().id();
        Mode mode = Mode.MATCH;
        boolean enabled = false;
        for (String scope : new String[]{"global",parent,room}) {
            for (var p : settings) {
                if (!p.scope().equals(scope)) continue;
                if (p.voice()!=null) voice=p.voice();
                if (p.mode()!=null) mode=p.mode();
                if ("global".equals(scope)) enabled=p.enabled();
            }
        }
        return new Choice(voice,mode,enabled);
    }

    public Choice choice(String owner,String parent,String room) {
        var value=inherit(mapper.settings(owner),parent,room);
        return cloud.configured() ? value : new Choice(value.voice(),value.mode(),false);
    }

    Choice replyChoice(String owner,UUID turn,boolean web,java.util.function.Predicate<String> supported) {
        if (web) return choice(owner,"web",null);
        return mapper.replyScope(owner,turn).filter(s->supported.test(s.application()))
                .map(s -> choice(owner,s.parent(),s.scope())).orElse(null);
    }

    public record Format(Mode mode,boolean personal,boolean split,String dialect,String tone) {}
    public record Plan(Choice choice,Mode mode,boolean split,boolean explicit,SpeechStyle style) {
        public boolean spoken() { return choice.enabled() && (mode==Mode.VOICE || mode==Mode.BOTH); }
    }

    public Plan plan(String owner,String parent,String room,UUID turn,boolean incomingVoice) {
        var choice=choice(owner,parent,room);
        var format=turn==null ? null : mapper.format(turn).orElse(null);
        var style = format == null || format.mode()==Mode.TEXT ? SpeechStyle.DEFAULT :
                new SpeechStyle(format.dialect(),format.tone());
        if (format!=null && (format.personal() || choice.mode()==Mode.AUTO))
            return new Plan(choice,format.mode(),format.split(),true,style);
        Mode mode=choice.mode()==Mode.MATCH ? (incomingVoice ? Mode.VOICE : Mode.TEXT) : choice.mode();
        return new Plan(choice,mode,false,false,style);
    }

    public boolean enabled(String owner) {
        return cloud.configured() && choice(owner,null,null).enabled();
    }

    private void requireEnabled(String owner) {
        if (!enabled(owner)) throw new ResponseStatusException(HttpStatus.CONFLICT,"请在「设置 → 声音」中启用云端语音");
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,"找不到该声音或入口");
    }

    private VoiceMapper.Profile profile(String owner,String id) {
        return mapper.profiles(owner).stream().filter(p->p.id().toString().equals(id) && p.workspace().equals(cloud.workspace))
                .findFirst().orElseThrow(VoiceService::missing);
    }

    private String resolve(String owner,String id) {
        if (BUILTIN.stream().anyMatch(s->s.id().equals(id))) return id;
        var p=profile(owner,id);
        if (!"OK".equals(p.status()) || p.remoteId()==null) throw invalid("声音不可用，请重新选择");
        return p.remoteId();
    }

    public boolean current(String owner,Choice expected,String parent,String room) {
        if (!expected.enabled() || !choice(owner,parent,room).equals(expected)) return false;
        try { resolve(owner,expected.voice()); return true; }
        catch (ResponseStatusException invalid) { return false; }
    }

    public String hear(String owner,byte[] data) {
        return hear(owner,data,()->true);
    }

    public String hear(String owner,byte[] data,BooleanSupplier current) {
        requireEnabled(owner);
        var recording=Wave.read(data);
        // Check the source after conversion, immediately before handing audio to the provider.
        if (!current.getAsBoolean()) throw new ResponseStatusException(HttpStatus.CONFLICT,"语音来源授权已变化");
        var text=cloud.transcribe(recording);
        requireEnabled(owner);
        if (!current.getAsBoolean()) throw new ResponseStatusException(HttpStatus.CONFLICT,"语音来源授权已变化");
        return text;
    }

    /** Split only for the provider's request size. Output remains one recording. */
    public Wave render(String owner, Plan plan, String text) {
        return render(owner, plan.choice().voice(), text, plan.style());
    }

    public Wave render(String owner,String voice,String text) {
        return render(owner,voice,text,SpeechStyle.DEFAULT);
    }

    private Wave render(String owner,String voice,String text,SpeechStyle style) {
        requireEnabled(owner);
        if (text==null || text.isBlank() || text.length()>20000) throw invalid("请提供可朗读的正文");
        var clips=new ArrayList<Wave>();
        for (String section : sections(text,500)) {
            requireEnabled(owner);
            clips.add(cloud.speak(section,resolve(owner,voice),style));
        }
        requireEnabled(owner);
        resolve(owner,voice);
        return clips.size()==1 ? clips.getFirst() : Wave.join(clips);
    }

    public static List<String> sections(String text,int max) {
        var result=new ArrayList<String>();
        var breaks=BreakIterator.getSentenceInstance(Locale.CHINESE);
        breaks.setText(text);
        int offset=0;
        while (offset<text.length()) {
            int end=text.length();
            if (end-offset>max) {
                end=breaks.preceding(offset+max+1);
                if (end<=offset) {
                    end=offset+max;
                    if (Character.isHighSurrogate(text.charAt(end-1))) end--;
                }
            }
            var section=text.substring(offset,end);
            if (!section.isBlank()) result.add(section);
            offset=end;
        }
        return result;
    }

    void create(String owner,String name,Wave sample,boolean consent) {
        requireEnabled(owner);
        if (!consent || name==null || name.isBlank() || name.length()>40) throw invalid("请填写名称并确认样本授权");
        if (sample.rate()<16000 || sample.seconds()<3 || sample.seconds()>60) throw invalid("请提供 3–60 秒、至少 16 kHz 的录音");
        var id=UUID.randomUUID();
        mapper.start(id,owner,name.strip(),cloud.workspace);
        try {
            String remote=cloud.create(sample,id.toString().replace("-","").substring(0,10));
            mapper.update(owner,id,remote,"CREATING","DEPLOYING");
        } catch (SpeechCloud.Rejected rejection) {
            mapper.rejected(owner,id);
            throw rejection;
        }
    }

    void refresh(String owner,String id) {
        var p=profile(owner,id);
        if ("DELETING".equals(p.status())) throw invalid("请重试删除");
        String remote=p.remoteId();
        if (remote==null) remote=cloud.find(id.replace("-","").substring(0,10));
        if (remote==null) throw invalid("尚未查到创建结果，请稍后刷新。请勿重复提交");
        mapper.update(owner,p.id(),remote,p.status(),cloud.status(remote));
    }

    void delete(String owner,String id) {
        var p=profile(owner,id);
        if (p.remoteId()==null) throw invalid("请先刷新确认云端创建结果");
        if (mapper.update(owner,p.id(),p.remoteId(),p.status(),"DELETING")==0) throw missing();
        cloud.delete(p.remoteId());
        mapper.deleted(owner,p.id());
    }

    public void attach(String owner,UUID conversation,UUID message,UUID clip,String text) {
        if (mapper.attach(clip,owner,conversation,message,text)!=1) throw invalid("录音已失效或转写不匹配");
    }

    @Scheduled(fixedDelay=600000)
    void discardDrafts() {
        if (schema.isReady()) mapper.expire();
    }
}
