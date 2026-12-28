package com.linkmind.channel;

import com.linkmind.conversation.ConversationSchema;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.UUID;
import static com.linkmind.channel.ChannelMapper.*;

@Service
public class ChannelControl {
    private final ChannelMapper channels;
    private final TransactionTemplate tx;
    private final ConversationSchema schema;

    public ChannelControl(ChannelMapper channels,TransactionTemplate tx,ConversationSchema schema) {
        this.channels=channels;
        this.tx=tx;
        this.schema=schema;
    }

    public record Handoff(String action,long revision) {}
    public record Panel(Status status,java.util.List<UUID> unresolved,String label,int textLimit,int fileLimit,String sendBlock) {}
    public record Status(Control control,java.util.List<PendingSend> uncertain,java.util.List<Control> history) {}

    @Scheduled(fixedDelay=10000)
    void expire() {
        if (schema.isReady()) for (var due:channels.dueControls())
            tx.executeWithoutResult(t->current(due.owner(),due.resource()));
    }

    // Use the same lock as the inbox and every outbox claim, including split voice replies.
    private Control current(String owner,UUID resource) {
        channels.lockThreadRoute(owner,resource).orElseThrow(ChannelInbox::missing);
        var state=channels.control(resource).orElse(new Control(0,"AUTO",null,null));
        if (state.expiresAt()==null || state.expiresAt().isAfter(OffsetDateTime.now())) return state;
        var next=new Control(state.revision()+1,"EXPIRE",state.expiresAt(),null);
        channels.controlChange(resource,owner,next);
        return next;
    }

    // The caller holds the connection lock until the manual action has been claimed.
    public boolean take(String owner,UUID target,long revision,java.util.List<UUID> reviewed,
                        tools.jackson.databind.node.ObjectNode options) {
        boolean held=change(owner,target,null,null).control().expiresAt()!=null;
        var next=change(owner,target,held?"EXTEND":"TAKE",revision);
        if (next.uncertain().isEmpty()) return true;
        var ids=next.uncertain().stream().map(PendingSend::id).toList();
        if (!held || !ids.equals(reviewed)) return false;
        var array=options.putArray("reviewed");
        ids.forEach(id->array.add(id.toString()));
        return true;
    }

    public Status change(String owner,UUID resource,String action,Long expected) {
        return tx.execute(t->{
            var state=current(owner,resource);
            var thread=channels.ownedThread(owner,resource).orElseThrow(ChannelInbox::missing);
            var connection=channels.forThread(owner,resource).orElseThrow(ChannelInbox::missing);
            if (action!=null) {
                boolean held=state.expiresAt()!=null;
                if (expected==null || expected!=state.revision() || !thread.available() ||
                        !(held ? "RETURN".equals(action)||"EXTEND".equals(action) : "TAKE".equals(action)))
                    throw new ResponseStatusException(HttpStatus.CONFLICT,"会话控制权已变化，请刷新后重试");
                var now=OffsetDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
                state=new Control(state.revision()+1,action,now,"RETURN".equals(action)?null:now.plusMinutes(30));
                channels.controlChange(resource,owner,state);
                if (!held) {
                    channels.cancelPending(connection.id(),thread.threadId());
                    channels.pausePrivate(connection.id(),thread.threadId());
                    channels.pauseWork(connection.id(),thread.threadId());
                    channels.pauseNotices(connection.id(),resource);
                }
            }
            return new Status(state,channels.uncertain(connection.id(),thread.threadId()),channels.handoffs(resource));
        });
    }
}
