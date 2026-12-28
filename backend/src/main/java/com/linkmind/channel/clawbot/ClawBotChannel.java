package com.linkmind.channel.clawbot;

import com.linkmind.account.AccountAccess;
import com.linkmind.channel.*;
import com.linkmind.channel.ChannelMapper.Connection;
import com.linkmind.connector.oauth.ConnectorVault;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

@Service
record ClawBotChannel(ChannelMapper channels,ChannelInbox inbox,ChannelReplies replies,AccountAccess access,
                      ClawBotApi api,ClawBotStore store,ClawBotArchive archive,ClawBotDelivery delivery,
                      ConnectorVault vault,ObjectMapper json,TransactionTemplate tx) implements BotChannel {
    @Bean
    static ChannelTools.Features clawBotFeatures() {
        return new ChannelTools.Features("clawbot",Set.of("TEXT"),Set.of(),ChannelText.PLAIN_TEXT);
    }

    public String application() { return "clawbot"; }
    public String label() { return "微信 ClawBot"; }
    public String accountIdType() { return "iLink Bot ID"; }
    public Reader reader() { return archive; }
    public ManualDelivery manualDelivery() { return delivery; }
    public String pollStatus(UUID id) { return store.status(id); }
    public String refresh(String owner) { return configuredFor(owner) ? "READY" : "UNCONFIGURED"; }
    public boolean supports(ChannelMapper.Permissions grants,ChannelMapper.Access resource) {
        return grants!=null && !grants.archiveRead() && !grants.recordMemory() && !grants.receiveReplies()
                && (resource==null || !resource.observeAll() && !Boolean.TRUE.equals(resource.explore())
                    && !Boolean.TRUE.equals(resource.observeMemory()) && !Boolean.TRUE.equals(resource.ownerRequests())
                    && !Boolean.TRUE.equals(resource.naturalReplies()));
    }
    public void deliver(Connection c) { delivery.run(c); }
    public boolean currentQuestion(Connection c,ChannelMapper.Inbound e) { return delivery.source(c,e)!=null; }

    public void poll(Connection c) {
        UUID lease=UUID.randomUUID();
        var account=store.acquire(c.id(),lease);
        if (account==null) return;
        String status="RECONNECTING";
        int delay=5;
        try {
            var cursor=account.cursor()==null ? "" : vault.open(ClawBotApi.key(c)+":cursor",account.cursor());
            var response=api.call(c,account,"getupdates",json.createObjectNode().put("get_updates_buf",cursor));
            int error=ClawBotApi.error(response);
            if (error!=0) throw new ClawBotApi.Failure(error);
            var messages=response.path("msgs");
            if (response.hasNonNull("msgs") && !messages.isArray()) return;
            String next=response.path("get_updates_buf").asString("");
            if (!response.has("ret") && !messages.isArray() && next.isBlank()) return;
            if (!next.isBlank() || !messages.isEmpty()) {
                String cipher=next.isBlank() ? null : vault.seal(ClawBotApi.key(c)+":cursor",next);
                // An iLink cursor acknowledges the entire batch. Roll back all inputs on any persistence failure.
                tx.executeWithoutResult(t->{
                    var current=channels.lockConnection(c.ownerId(),c.id()).orElse(null);
                    if (current==null || !current.enabled() || current.version()!=c.version() || !access.active(c.ownerId())
                            || store.commitCursor(c.id(),lease,cipher)!=1) return;
                    for (var message:messages) {
                        accept(current,account,message);
                        current=channels.connection(c.ownerId(),c.id()).orElseThrow();
                        // A successful pairing cannot authorize other messages in the same batch.
                        if (current.version()!=c.version()) break;
                    }
                });
            }
            status="LISTENING";
            delay=0;
        } catch (ClawBotApi.Failure failure) {
            if (failure.loginRequired()) { status="LOGIN_REQUIRED"; delay=3600; }
        } finally { store.release(c.id(),lease,status,delay); }
    }

    private void accept(Connection c,ClawBotStore.Account a,JsonNode msg) {
        String peer=a.peer(),id=msg.path("message_id").asString("");
        long ms=msg.path("create_time_ms").asLong(0);
        if (!peer.equals(msg.path("from_user_id").asString("")) || !c.accountId().equals(msg.path("to_user_id").asString(""))
                || !msg.path("group_id").asString("").isEmpty() || msg.path("message_type").asInt()!=1
                || (msg.hasNonNull("message_state") && msg.path("message_state").asInt()!=2)
                || !id.matches("[1-9][0-9]{0,19}") || ms<=0 || ms>System.currentTimeMillis()+5000) return;
        var at=Instant.ofEpochMilli(ms).atOffset(ZoneOffset.UTC);
        if (msg.path("delete_time_ms").asLong(0)>0) {
            if (store.recall(c.id(),id)>0) inbox.changed(c,c.cursor(),c.cursor()+1,peer,id,id);
            return;
        }
        if (!at.isAfter(a.since())) return;
        var items=msg.path("item_list");
        if (!items.isArray() || items.isEmpty()) return;
        var text=new java.util.StringJoiner("\n");
        var parts=new java.util.ArrayList<ClawBotMedia.Part>();
        var caption=new java.util.StringJoiner("\n");
        boolean media=channels.permissions(c.ownerId(),c.id()).orElseThrow().mediaRead();
        for (var item:items) {
            var attachment=media && parts.size()<6 ? ClawBotMedia.part(item) : null;
            if (attachment!=null) parts.add(attachment);
            String part=switch(item.path("type").asInt()) {
                case 1 -> item.path("text_item").path("text").asString("");
                case 2 -> "[图片]";
                case 3 -> {
                    String transcript=attachment!=null ? attachment.transcript() : media ? item.path("voice_item").path("text").asString("") : "";
                    yield transcript.isBlank() ? "[语音，未取得转写]" : transcript;
                }
                case 4 -> "[文件]";
                case 5 -> "[视频]";
                default -> "";
            };
            if (ChannelInbox.linkCode(part.strip()) && (items.size()!=1 || item.path("type").asInt()!=1
                    || item.hasNonNull("ref_msg"))) return;
            if (!part.isBlank()) {
                text.add(part);
                if (attachment==null || !attachment.transcript().isBlank()) caption.add(part);
            }
        }
        String body=text.toString();
        if (body.isBlank() || body.length()>16000 || body.indexOf(0)>=0) return;
        if (ChannelInbox.linkCode(body.strip())) {
            if (items.size()!=1) return;
        } else {
            if (!delivery.paired(c,peer)) return;
            var key=ClawBotApi.key(c)+":"+id;
            String context=msg.path("context_token").asString("");
            if (store.add(c.id(),new ClawBotStore.Row(0,id,at,body,false,
                    context.isBlank()?null:vault.seal(key+":context",context),
                    archive.seal(c,id,caption.toString(),parts)))!=1) return;
        }
        boolean images=!parts.isEmpty() && parts.stream().allMatch(p->"image".equals(p.kind()));
        inbox.receiveRecorded(c,c.cursor(),c.cursor()+1,new Incoming(peer,id,body,at,images,!images && !parts.isEmpty()),null,at);
    }

    private record Incoming(String sender,String id,String text,OffsetDateTime occurredAt,boolean image,boolean attachment)
            implements ChannelInbox.Incoming {
        public String thread() { return sender; }
        public String kind() { return "direct"; }
        public String title() { return "我的微信"; }
        public boolean verifiedSender() { return true; }
        public String serverId() { return id; }
        public String quote() { return null; }
        public ChannelMapper.Trigger trigger() { return ChannelMapper.Trigger.DIRECT; }
    }
}
