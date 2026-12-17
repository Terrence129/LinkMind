package com.linkmind.channel;

import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.channel.VoiceParts.Part;
import com.linkmind.conversation.session.Session;
import com.linkmind.voice.VoiceService;
import com.linkmind.voice.VoiceService.Mode;
import com.linkmind.voice.VoiceService.Plan;
import com.linkmind.voice.Wave;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.function.BooleanSupplier;

/** Prepare once, claim the original outbox entry and verify each native delivery separately. */
@Component
public record ChannelVoice(VoiceService voices, ChannelMapper channel, ChannelInbox inbox,
                           VoiceParts parts, TransactionTemplate tx, ChannelTools capabilities) {
    public record Audio(String source,String digest) {}
    public interface Transport {
        default int maxSeconds() { return Integer.MAX_VALUE; }
        default boolean supportsCopy() { return true; }
        Audio prepare(Connection c,Wave wave);
        DeliveryReceipt exchange(Connection c,Part part,boolean submit);
    }

    public record Reply(UUID id,String thread,UUID turn,boolean spoken,boolean work) {}
    private record Segment(String text,Wave wave) {}

    public Reply reply(ChannelMapper.Inbound item,boolean spoken) {
        var turn=channel.ownerExecution(item.id()).orElse(item.privateTurnId()==null ? item.turnId() : item.privateTurnId());
        return new Reply(item.id(),item.destination(),turn,spoken,false);
    }

    public static Reply work(ChannelMapper.WorkNotice notice) {
        return new Reply(notice.id(),notice.threadId(),notice.sourceTurn(),false,true);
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

    public boolean start(Connection c,Reply r,String text,boolean supportsVoice,BooleanSupplier sourceCurrent,
                         Transport transport) {
        var p=plan(c,r);
        if (!p.spoken() || !supportsVoice || !capabilities.voiceReplies(c.application())) {
            if (p.explicit() && p.mode()!=Mode.TEXT) { stopQueued(r,"CANCELLED"); return true; }
            return false;
        }
        if (p.mode()==Mode.BOTH && !transport.supportsCopy()) { stopQueued(r,"FAILED"); return true; }
        if (!sourceCurrent.getAsBoolean()) { stopQueued(r,"CANCELLED"); return true; }
        var prepared=new ArrayList<Part>();
        try {
            var segments=new ArrayList<Segment>();
            render(c,r,p,text,segments,transport.maxSeconds());
            for (var segment : segments) {
                if (!allowed(c,r,p) || !sourceCurrent.getAsBoolean()) {
                    stopQueued(r,"CANCELLED");
                    return true;
                }
                var audio=transport.prepare(c,segment.wave());
                prepared.add(part(c,r,p,prepared.size(),segment.text(),audio.source(),audio.digest()));
            }
            if (p.mode()==Mode.BOTH) prepared.add(part(c,r,p,prepared.size(),text,null,null));
        } catch (ResponseStatusException | IllegalArgumentException failure) {
            // Text fallback is safe only before the first dispatch and without an explicit voice request.
            if (!p.explicit() && p.mode()!=Mode.BOTH && allowed(c,r,p) && sourceCurrent.getAsBoolean()) return false;
            stopQueued(r,"FAILED");
            return true;
        }
        if (!sourceCurrent.getAsBoolean()) { stopQueued(r,"CANCELLED"); return true; }
        boolean claimed=Boolean.TRUE.equals(tx.execute(status->{
            if (!allowed(c,r,p)) { stopQueued(r,"CANCELLED"); return false; }
            if (!(r.work()?inbox.claimWorkNotice(c,r.id()):inbox.claimSend(c,r.id()))) return false;
            prepared.forEach(parts::add);
            return true;
        }));
        if (claimed) resume(c,r,sourceCurrent,transport);
        return true;
    }

    private Part part(Connection c,Reply r,Plan p,int index,String text,String source,String hash) {
        return new Part(r.id(),index,c.id(),r.thread(),
                p.choice().voice(),p.mode().name(),Session.digest(text),source,hash,text,"READY",null,null);
    }

    private void render(Connection c,Reply r,Plan plan,String text,List<Segment> target,int seconds) {
        if (!allowed(c,r,plan) || target.size()>=16) throw new IllegalArgumentException();
        var wave=voices.render(c.ownerId(),plan,text);
        if (wave.seconds()<=seconds) { target.add(new Segment(text,wave)); return; }
        if (!plan.split() || text.length()<4) throw new IllegalArgumentException();
        int limit=Math.max(2,text.length()/2);
        for (var segment : VoiceService.sections(text,limit)) render(c,r,plan,segment,target,seconds);
    }

    public boolean resume(Connection c,Reply r,BooleanSupplier sourceCurrent,Transport transport) {
        var list=parts.list(r.id());
        if (list.isEmpty()) return false;
        String single=null;
        for (var part : list) {
            if (!part.thread().equals(r.thread()) || !part.connection().equals(c.id())
                    || !part.hash().equals(Session.digest(part.body()))) { finish(r,"UNKNOWN",null,null); return true; }
            if ("ACCEPTED".equals(part.state())) continue;
            boolean submit="READY".equals(part.state());
            if (submit) {
                var p="ARTIFACT".equals(part.mode()) ? null : plan(c,r);
                BooleanSupplier current=()->p==null ? inbox.currentReply(c,r.id(),false) :
                        p.spoken() && p.choice().voice().equals(part.voice()) && p.mode().name().equals(part.mode())
                                && allowed(c,r,p);
                if (!sourceCurrent.getAsBoolean() || !current.getAsBoolean()) {
                    if (parts.cancel(r.id(),part.part())!=1) return true;
                    parts.stop(r.id());
                    finish(r,part.part()==0 ? "CANCELLED":"UNKNOWN",null,null);
                    return true;
                }
                if (!Boolean.TRUE.equals(tx.execute(status->current.getAsBoolean() && parts.claim(r.id(),part.part())==1)))
                    return true;
            } else if (!Set.of("DISPATCHED","UNKNOWN").contains(part.state())) {
                finish(r,part.part()==0 ? part.state() : "UNKNOWN",list.size()==1 ? part.job() : null,null);
                return true;
            }
            var receipt=transport.exchange(c,part,submit);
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

    public void stopQueued(Reply r,String state) {
        if (r.work()) channel.stopQueuedWorkNotice(r.id(),state);
        else channel.stopQueuedReply(r.id(),state);
    }

    private void finish(Reply r,String state,String job,String server) {
        if (r.work()) channel.workNoticeState(r.id(),state,job,server);
        else inbox.receipt(r.id(),new DeliveryReceipt(state,job,server,null));
    }
}
