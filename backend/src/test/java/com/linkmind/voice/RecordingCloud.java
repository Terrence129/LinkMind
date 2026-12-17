package com.linkmind.voice;

import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A deterministic PCM source for channel replay. Never contacts the speech provider. */
public final class RecordingCloud extends SpeechCloud {
    public final List<String> scripts=new CopyOnWriteArrayList<>();
    public final List<String> dialects=new CopyOnWriteArrayList<>();
    public volatile boolean fail;

    public RecordingCloud() { super(new ObjectMapper(),"workspace","fixture"); }

    @Override Wave speak(String text,String voice,SpeechStyle style) {
        scripts.add(text);
        dialects.add(style.dialect());
        if (fail) throw unavailable();
        return new Wave(24000,new byte[48000*35]);
    }
}
