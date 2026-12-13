package com.linkmind.channel.wechat;

import com.linkmind.Sha256;
import com.linkmind.channel.ChannelAudio;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.voice.VoiceService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import static com.linkmind.channel.wechat.WechatMessage.field;

/** Select the bridge's playable copy, never the encrypted transport bytes or message XML. */
@Component
record WechatAudio(WechatClient client, VoiceService voices, ChannelMapper channels, ChannelAudio arrivals) {
    record Recording(byte[] data,String digest) {}

    boolean permitted(ChannelMapper.Connection c) {
        return voices.enabled(c.ownerId()) && readable(c);
    }

    boolean readable(ChannelMapper.Connection c) {
        return channels.connection(c.ownerId(),c.id()).filter(v->v.enabled()
                && v.version()==c.version() && v.accountId().equals(c.accountId()) && v.ownUsername().equals(c.ownUsername()))
                .isPresent() && channels.permissions(c.ownerId(),c.id()).filter(p->p.mediaRead() && p.version()==c.version()).isPresent();
    }

    Recording read(String account,String message) {
        var list=client.read(account,"/messages/"+WechatClient.segment(message)+"/media");
        for (var asset : list.path("items")) {
            var data=read(account,message,asset);
            if (data!=null) return data;
        }
        return null;
    }

    Recording read(String account,String message,JsonNode asset) {
        if (!account.equals(field(asset,"accountId")) || !message.equals(field(asset,"messageId")))
            throw new IllegalArgumentException();
        if (!"audio/wav".equalsIgnoreCase(field(asset,"contentType")) || !"available".equals(field(asset,"state"))
                || field(asset,"id").isBlank()) return null;
        var bytes=client.audio(account,field(asset,"id"));
        String digest=hash(bytes);
        if ((asset.hasNonNull("byteLength") && bytes.length!=asset.path("byteLength").asLong(-1))
                || (asset.hasNonNull("sha256") && !digest.equalsIgnoreCase(field(asset,"sha256"))))
            throw new IllegalArgumentException();
        return new Recording(bytes,digest);
    }

    String hear(ChannelMapper.Connection c,Recording audio) {
        if (!permitted(c)) throw new IllegalArgumentException();
        String text=voices.hear(c.ownerId(),audio.data());
        if (!permitted(c)) throw new IllegalArgumentException();
        return text;
    }

    boolean matches(ChannelMapper.Connection connection,WechatMessage current,String original) {
        if (!current.spoken()) return current.text().equals(original);
        if (!permitted(connection)) return false;
        var source=arrivals.source(connection.ownerId(),connection.id(),current.thread(),current.id()).orElse(null);
        if (source==null || !source.server().equals(current.serverId()) || !source.transcript().equals(original)) return false;
        var audio=read(connection.accountId(),current.id());
        return audio!=null && source.digest().equals(audio.digest());
    }

    static String hash(byte[] bytes) {
        return Sha256.hex(bytes);
    }
}
