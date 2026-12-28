package com.linkmind.channel.telegram;

import com.linkmind.Sha256;
import com.linkmind.channel.*;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.archive.RecentDiscussion;
import com.linkmind.media.MediaReader;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

@Component
record TelegramMedia(TelegramApi api,TelegramStore store,ChannelAudio audio,ChannelInbox inbox,
                     MediaReader reader,ObjectMapper json,RecentDiscussion recent) {

    String context(ChannelEndpoint.Quote reply,Map<String,Long> targets) {
        return context(reply,targets,null,null);
    }

    String context(ChannelEndpoint.Quote reply,Map<String,Long> targets,String filename,String caption) {
        if (reply==null && targets.isEmpty() && filename==null) return null;
        var data=json.createObjectNode();
        if (filename!=null) data.put("filename",filename).put("caption",caption);
        if (reply!=null) data.set("reply",json.valueToTree(reply));
        if (!targets.isEmpty()) data.set("targets",json.valueToTree(targets));
        return data.toString();
    }

    TelegramStore.Row row(Connection c,TelegramMessage m) {
        String context=m.spoken() || audio.waiting(c.id(),m.thread())
                ? json.writeValueAsString(m) : context(m.reply(),m.targets(),m.filename(),m.caption());
        return new TelegramStore.Row(m.thread(),Long.parseLong(m.id()),m.sender(),m.senderName(),m.text(),
                m.occurredAt(),false,m.media(),m.file(),context);
    }

    // ChannelAudio holds subsequent messages behind a pending transcription in this thread.
    void resolve(Connection c) {
        for (var a:audio.pending(c.ownerId(),c.id())) {
            if (audio.claim(a)!=1) continue;
            String state="CANCELLED";
            try {
                if (!inbox.mayRead(c,a)) continue;
                var row=store.message(c.id(),a.thread(),Long.parseLong(a.message()));
                if (row==null || row.outgoing()) continue;
                var m=json.readValue(row.context(),TelegramMessage.class);
                if (!ChannelInbox.matches(a,m)) continue;
                String digest=null;
                if (a.spoken()) {
                    if (!reader.voices().enabled(c.ownerId())) continue;
                    var bytes=api.download(c,row.file(),8*1024*1024);
                    if (!inbox.mayRead(c,a)) continue;
                    var result=reader.read(c.ownerId(),row.media(),bytes,0,false,true,()->inbox.mayRead(c,a) && row.equals(store.message(c.id(),a.thread(),row.id())));
                    String transcript=result.evidence().path("transcript").asString("").strip();
                    if (transcript.isBlank() || transcript.length()>16000) {
                        state="UNAVAILABLE";
                        continue;
                    }
                    digest=Sha256.hex(bytes);
                    m=m.transcript(transcript);
                }
                if (row.equals(store.message(c.id(),a.thread(),row.id())))
                    inbox.resume(c,a,m,digest,recent.read(c,m));
            } catch (RuntimeException unavailable) {
                state=a.attempts()<2 ? "WAITING" : "UNAVAILABLE";
            } finally {
                audio.finish(a,state,null,null,null);
            }
        }
    }

    boolean matches(Connection c,TelegramStore.Row row,String text) {
        if (!"ogg".equals(row.media())) return row.text().equals(text);
        return audio.source(c.ownerId(),c.id(),row.thread(),Long.toString(row.id()))
                .map(s->s.transcript().equals(text)).orElseGet(()->row.text().equals(text));
    }
}
