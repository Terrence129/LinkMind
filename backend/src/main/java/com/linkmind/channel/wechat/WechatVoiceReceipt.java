package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

import static com.linkmind.channel.wechat.WechatMessage.field;

/** A media job can be accepted even when only some of its native voice notes were accepted. */
final class WechatVoiceReceipt {
    static DeliveryReceipt check(WechatClient client,ObjectMapper json,String account,String thread,String source,
                         String expectedJob,JsonNode job,JsonNode previous) {
        var current=verify(key->client.read(account,"/messages/"+WechatClient.segment(key)),json,account,thread,source,expectedJob,job);
        return reconcile(json,previous,current);
    }

    /** A later, shorter job response can't erase a known segment or replace an accepted message. */
    static DeliveryReceipt reconcile(ObjectMapper json,JsonNode previous,DeliveryReceipt current) {
        if (previous==null || current.evidence()==null) return current;
        var before=previous.path("items");
        var after=json.readTree(current.evidence()).path("items");
        var uncertain=new DeliveryReceipt("UNKNOWN",current.sendId(),null,null);
        if (before.size()>after.size()) return uncertain;
        for (int i=0;i<before.size();i++) {
            var original=before.get(i);
            if (original.hasNonNull("serverId") && (!original.path("serverId").equals(after.get(i).path("serverId"))
                    || !original.path("messageId").equals(after.get(i).path("messageId")))) return uncertain;
        }
        return current;
    }

    static DeliveryReceipt verify(java.util.function.Function<String,JsonNode> lookup,ObjectMapper json,String account,String thread,
                          String source,String expectedJob,JsonNode job) {
        String id=field(job,"id");
        if (id.isBlank() || (expectedJob!=null && !expectedJob.equals(id)) || !"send".equals(field(job,"kind"))
                || !account.equals(field(job,"accountId")) || !thread.equals(field(job,"threadId"))
                || source.isBlank() || !source.equals(field(job,"sourceId"))) return new DeliveryReceipt("UNKNOWN",null,null,null);
        var result=job.path("result");
        var chunks=result.path("chunks");
        var ids=result.path("messageIds");
        var proof=json.createObjectNode();
        var items=proof.putArray("items");
        String state=field(job,"state");
        String projection=field(result,"profileProjection");
        boolean valid=chunks.isArray() && !chunks.isEmpty() && chunks.size()<=256;
        var messages=new HashMap<String,String>();
        var localIds=new HashSet<String>();
        if (ids.isArray() && ids.size()<=256) {
            for (var local : ids) {
                String key=local.asString("");
                if (!local.isString() || !WechatMessage.valid(key,4096) || !localIds.add(key)) { valid=false; continue; }
                try {
                    var row=lookup.apply(key);
                    String server=field(row,"serverId");
                    if (!key.equals(field(row,"id")) || !account.equals(field(row,"accountId"))
                            || !thread.equals(field(row,"threadId")) || !"outgoing".equals(field(row,"direction"))
                            || row.path("type").asInt(0)!=34 || row.hasNonNull("recall") || server.isBlank()
                            || messages.putIfAbsent(server,key)!=null) valid=false;
                } catch (WechatClient.Unavailable unavailable) { valid=false; }
            }
        } else valid=false;
        Set<String> servers=new HashSet<>();
        String first=null;
        int verified=0;
        boolean allFailed=true,review=false;
        if (chunks.isArray() && chunks.size()<=256) {
            for (int i=0;i<chunks.size();i++) {
                var chunk=chunks.get(i);
                String partState=field(chunk,"state"), server=field(chunk,"serverMessageId");
                var item=items.addObject().put("index",i).put("state",partState);
                if (!"failed".equals(partState) && !"cancelled".equals(partState)) allFailed=false;
                if ("needs_review".equals(partState)) review=true;
                if (!chunk.path("index").isIntegralNumber() || chunk.path("index").asLong(-1)!=i
                        || !"accepted".equals(partState) || server.isBlank() || !servers.add(server)
                        || !messages.containsKey(server)) { valid=false; continue; }
                item.put("serverId",server).put("messageId",messages.get(server));
                if (first==null) first=server;
                verified++;
            }
        }
        proof.put("verified",verified).put("partial",verified>0 && (!valid || verified!=chunks.size()));
        String outcome="UNKNOWN";
        if ("accepted".equals(state) && (projection.isBlank() || "complete".equals(projection))
                && valid && messages.size()==chunks.size() && ids.size()==chunks.size()
                && (field(job,"serverMessageId").isBlank() || servers.contains(field(job,"serverMessageId"))))
            outcome="ACCEPTED";
        else if (!review && !"unknown".equals(projection)
                && (Set.of("queued","running","submitting").contains(state)
                || ("accepted".equals(state) && "pending".equals(projection)))) outcome="DISPATCHED";
        else if (Set.of("failed","cancelled").contains(state) && allFailed && ids.isEmpty()
                && field(job,"serverMessageId").isBlank() && (chunks.isMissingNode() || chunks.isArray() && chunks.size()<=256))
            outcome=state.toUpperCase(Locale.ROOT);
        return new DeliveryReceipt(outcome,id,"ACCEPTED".equals(outcome) && chunks.size()==1 ? first : null,proof.toString());
    }
}
