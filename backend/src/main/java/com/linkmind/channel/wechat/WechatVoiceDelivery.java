package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelVoice;
import com.linkmind.channel.ChannelVoice.Reply;
import com.linkmind.channel.ChannelVoice.Audio;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.VoiceParts;
import com.linkmind.channel.VoiceParts.Part;
import com.linkmind.conversation.session.Session;
import com.linkmind.voice.Wave;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.function.BooleanSupplier;

import static com.linkmind.channel.wechat.WechatClient.segment;

@Component
record WechatVoiceDelivery(ChannelVoice delivery, WechatClient client, ChannelInbox inbox,
                           VoiceParts parts, TransactionTemplate tx, ObjectMapper json) implements ChannelVoice.Transport {
    public int maxSeconds() { return 60; }

    public Audio prepare(Connection c, Wave wave) {
        var bytes=wave.bytes();
        try {
            var source=client.upload(c.accountId(),bytes).path("id").asString("");
            if (source.isBlank()) throw new IllegalArgumentException();
            return new Audio(source,WechatAudio.hash(bytes));
        } catch (WechatClient.Unavailable failure) { throw new IllegalArgumentException(); }
    }

    boolean startArtifact(Connection c,Reply r,WechatDispatch.Request text,com.linkmind.media.MediaMapper.Artifact file,
                          BooleanSupplier sourceCurrent) {
        try {
            boolean image="png".equals(file.kind());
            var upload=client.upload(c.accountId(),file.name(),image?"image/png":"application/octet-stream",file.payload());
            String source=upload.path("id").asString("");
            if (source.isBlank() || !sourceCurrent.getAsBoolean()) { delivery.stopQueued(r,"FAILED"); return true; }
            var prepared=new ArrayList<Part>();
            String body=text.body().toString();
            if (!text.body().path("text").asString("").isBlank())
                prepared.add(new Part(r.id(),0,c.id(),r.thread(),"-","ARTIFACT",Session.digest(body),null,null,body,"READY",null,null));
            String kind=image?"image":"file";
            prepared.add(new Part(r.id(),prepared.size(),c.id(),r.thread(),"-","ARTIFACT",Session.digest(kind),source,kind,kind,"READY",null,null));
            boolean claimed=Boolean.TRUE.equals(tx.execute(status->{
                if (!inbox.currentReply(c,r.id(),false) || !inbox.claimSend(c,r.id())) return false;
                prepared.forEach(parts::add);
                return true;
            }));
            if (claimed) delivery.resume(c,r,sourceCurrent,this);
        } catch (WechatClient.Unavailable failure) { delivery.stopQueued(r,"FAILED"); }
        return true;
    }

    public DeliveryReceipt exchange(Connection c,Part part,boolean submit) {
        String account=c.accountId();
        String key=UUID.nameUUIDFromBytes((part.operation()+"/"+part.part()).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        try {
            var body="ARTIFACT".equals(part.mode()) && part.source()==null
                    ? (tools.jackson.databind.node.ObjectNode) json.readTree(part.body())
                    : json.createObjectNode().put("threadId",part.thread());
            if ("ARTIFACT".equals(part.mode()) && part.source()!=null) body.put("kind",part.digest()).put("sourceId",part.source());
            else if (!"ARTIFACT".equals(part.mode()) && part.source()==null) body.put("text",part.body());
            else if (!"ARTIFACT".equals(part.mode())) body.put("kind","voice").put("sourceId",part.source());
            var response=submit ? client.submit(account,new WechatDispatch.Request("/sends",body),key)
                    : client.read(account,part.job()!=null && part.source()!=null && !"ARTIFACT".equals(part.mode()) ? "/media-jobs/"+segment(part.job())
                    : "/sends/by-idempotency-key?key="+key);
            if (part.source()!=null && !"ARTIFACT".equals(part.mode())) return WechatVoiceReceipt.check(client,json,account,part.thread(),part.source(),
                    part.job(),response,part.evidence()==null ? null : json.readTree(part.evidence()));
            return WechatChannel.receiptFor(account,part.thread(),part.job(),response);
        } catch (WechatClient.Unavailable uncertain) {
            // The durable claim remains. Only GET is allowed on recovery.
        }
        return new DeliveryReceipt("UNKNOWN",part.job(),null,null);
    }

}
