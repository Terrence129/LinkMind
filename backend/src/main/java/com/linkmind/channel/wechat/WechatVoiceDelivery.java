package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.channel.ChannelInbox;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.VoiceParts;
import com.linkmind.channel.VoiceParts.Part;
import com.linkmind.conversation.session.Session;
import com.linkmind.voice.VoiceService;
import com.linkmind.voice.VoiceService.Mode;
import com.linkmind.voice.VoiceService.Plan;
import com.linkmind.voice.Wave;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.function.BooleanSupplier;

import static com.linkmind.channel.wechat.WechatClient.segment;

/** Only renders an existing reply. The ordinary inbox or work notice retains the right to send it. */
@Component
record WechatVoiceDelivery(VoiceService voices, WechatClient client, ChannelMapper channel, ChannelInbox inbox,
                           VoiceParts parts, TransactionTemplate tx, ObjectMapper json) {

    record Reply(UUID id,String thread,UUID turn,boolean spoken,boolean work) {}
    private record Segment(String text,Wave wave) {}

    Reply reply(ChannelMapper.Inbound item,boolean spoken) {
        var turn=channel.ownerExecution(item.id()).orElse(item.privateTurnId()==null ? item.turnId() : item.privateTurnId());
        return new Reply(item.id(),item.destination(),turn,spoken,false);
    }

    Reply work(ChannelMapper.WorkNotice notice) {
        return new Reply(notice.id(),notice.threadId(),parts.origin(notice.id()),false,true);
    }

    private Plan plan(Connection c,Reply reply) {
        var parent=c.id();
        var room=channel.thread(c.ownerId(),c.id(),reply.thread()).orElseThrow().conversationId();
        return voices.plan(c.ownerId(),parent.toString(),room.toString(),reply.turn(),reply.spoken());
    }

    private boolean allowed(Connection c,Reply r,Plan p) {
        var parent=c.id();
        var room=channel.thread(c.ownerId(),c.id(),r.thread()).orElseThrow().conversationId();
        return voices.current(c.ownerId(),p.choice(),parent.toString(),room.toString())
                && inbox.currentReply(c,r.id(),r.work());
    }

    boolean start(Connection c,Reply r,String text,boolean supportsVoice,BooleanSupplier sourceCurrent) {
        var p=plan(c,r);
        if (!supportsVoice || !p.spoken()) {
            if (p.explicit() && p.mode()!=Mode.TEXT) { stopQueued(r,"CANCELLED"); return true; }
            return false;
        }
        if (!allowed(c,r,p)) { stopQueued(r,"CANCELLED"); return true; }
        var prepared=new ArrayList<Part>();
        try {
            var segments=new ArrayList<Segment>();
            render(c,r,p,text,segments);
            for (var segment : segments) {
                if (!allowed(c,r,p) || !sourceCurrent.getAsBoolean()) throw new IllegalArgumentException();
                var bytes=segment.wave().bytes();
                var upload=client.upload(c.accountId(),bytes);
                prepared.add(part(c,r,p,prepared.size(),segment.text(),upload.path("id").asString(),WechatAudio.hash(bytes)));
            }
            if (p.mode()==Mode.BOTH) prepared.add(part(c,r,p,prepared.size(),text,null,null));
        } catch (ResponseStatusException | IllegalArgumentException | WechatClient.Unavailable failure) {
            // No /sends request has been made at this point.
            if (!p.explicit() && p.mode()!=Mode.BOTH && allowed(c,r,p) && sourceCurrent.getAsBoolean()) return false;
            stopQueued(r,"FAILED");
            return true;
        }
        if (!sourceCurrent.getAsBoolean()) { stopQueued(r,"CANCELLED"); return true; }
        boolean claimed=Boolean.TRUE.equals(tx.execute(status->{
            if (!allowed(c,r,p)) return false;
            if (!(r.work()?inbox.claimWorkNotice(c,r.id()):inbox.claimSend(c,r.id()))) return false;
            prepared.forEach(parts::add);
            return true;
        }));
        if (claimed) resume(c,r,sourceCurrent);
        return true;
    }

    private Part part(Connection c,Reply r,Plan p,int index,String text,String source,String hash) {
        return new Part(r.id(),index,c.id(),r.thread(),
                p.choice().voice(),p.mode().name(),Session.digest(text),source,hash,text,"READY",null,null);
    }

    boolean startArtifact(Connection c,Reply r,WechatDispatch.Request text,com.linkmind.media.MediaMapper.Artifact file,
                          BooleanSupplier sourceCurrent) {
        try {
            boolean image="png".equals(file.kind());
            var upload=client.upload(c.accountId(),file.name(),image?"image/png":"application/octet-stream",file.payload());
            String source=upload.path("id").asString("");
            if (source.isBlank() || !sourceCurrent.getAsBoolean()) { stopQueued(r,"FAILED"); return true; }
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
            if (claimed) resume(c,r,sourceCurrent);
        } catch (WechatClient.Unavailable failure) { stopQueued(r,"FAILED"); }
        return true;
    }

    private void render(Connection c,Reply r,Plan plan,String text,List<Segment> target) {
        if (!allowed(c,r,plan) || target.size()>=16) throw new IllegalArgumentException();
        var wave=voices.render(c.ownerId(),plan,text);
        if (wave.seconds()<=60) { target.add(new Segment(text,wave)); return; }
        if (!plan.split() || text.length()<4) throw new IllegalArgumentException();
        int limit=Math.max(2,text.length()/2);
        for (var segment : VoiceService.sections(text,limit)) render(c,r,plan,segment,target);
    }

    boolean resume(Connection c,Reply r,BooleanSupplier sourceCurrent) {
        var list=parts.list(r.id());
        if (list.isEmpty()) return false;
        String single=null;
        for (var part : list) {
            if (!part.thread().equals(r.thread()) || !part.connection().equals(c.id())
                    || !part.hash().equals(Session.digest(part.body()))) { finish(r,"UNKNOWN",null,null); return true; }
            if ("ACCEPTED".equals(part.state())) continue;
            boolean submit="READY".equals(part.state());
            if (submit) {
                if ("ARTIFACT".equals(part.mode())) {
                    if (!sourceCurrent.getAsBoolean() || !inbox.currentReply(c,r.id(),false)) {
                        if (parts.cancel(r.id(),part.part())!=1) return true;
                        parts.stop(r.id());
                        finish(r,part.part()==0 ? "CANCELLED":"UNKNOWN",null,null);
                        return true;
                    }
                    if (!Boolean.TRUE.equals(tx.execute(status->inbox.currentReply(c,r.id(),false) && parts.claim(r.id(),part.part())==1))) return true;
                } else {
                var p=plan(c,r);
                if (!p.spoken() || !p.choice().voice().equals(part.voice()) || !p.mode().name().equals(part.mode())
                        || !sourceCurrent.getAsBoolean() || !allowed(c,r,p)) {
                    if (parts.cancel(r.id(),part.part())!=1) return true;
                    parts.stop(r.id());
                    finish(r,part.part()==0 ? "CANCELLED":"UNKNOWN",null,null);
                    return true;
                }
                if (!Boolean.TRUE.equals(tx.execute(status->allowed(c,r,p) && parts.claim(r.id(),part.part())==1)))
                    return true;
                }
            } else if (!Set.of("DISPATCHED","UNKNOWN").contains(part.state())) {
                finish(r,part.part()==0 ? part.state() : "UNKNOWN",list.size()==1 ? part.job() : null,null);
                return true;
            }
            var receipt=exchange(c.accountId(),part,submit);
            if (parts.receipt(r.id(),part.part(),receipt.state(),receipt.sendId(),receipt.evidence())!=1) return true;
            if (!"ACCEPTED".equals(receipt.state())) {
                String state=parts.list(r.id()).get(part.part()).state();
                if ("ACCEPTED".equals(state)) return true;
                finish(r,part.part()>0 && !"DISPATCHED".equals(state)?"UNKNOWN":state,list.size()==1 ? receipt.sendId() : null,null);
                return true;
            }
            single=receipt.serverId();
        }
        // A single message id must never stand for several different messages in a later quote.
        finish(r,"ACCEPTED",null,list.size()==1 ? single : null);
        return true;
    }

    private DeliveryReceipt exchange(String account,Part part,boolean submit) {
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

    private void stopQueued(Reply r,String state) {
        if (r.work()) channel.stopQueuedWorkNotice(r.id(),state);
        else channel.stopQueuedReply(r.id(),state);
    }

    private void finish(Reply r,String state,String job,String server) {
        if (r.work()) channel.workNoticeState(r.id(),state,job,server);
        else inbox.receipt(r.id(),new DeliveryReceipt(state,job,server,null));
    }
}
