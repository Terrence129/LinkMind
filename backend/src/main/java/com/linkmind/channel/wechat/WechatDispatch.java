package com.linkmind.channel.wechat;

import com.linkmind.channel.DeliveryReceipt;
import com.linkmind.conversation.notice.NoticeMapper.Notice;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.linkmind.channel.wechat.WechatClient.segment;
import static com.linkmind.channel.wechat.WechatMessage.field;

/** Construct a native action from trusted targets, never from a model-provided HTTP path. */
@Component
record WechatDispatch(WechatClient client, ObjectMapper json, com.linkmind.media.MediaMapper media) {
    @org.springframework.beans.factory.annotation.Autowired
    WechatDispatch {}
    WechatDispatch(WechatClient client,ObjectMapper json) { this(client,json,null); }

    // Only the winner of the approved notice claim may transfer the immutable artifact.
    void attach(String account,Notice task,Request request) {
        var options=json.readTree(task.composition());
        if (!options.path("generated").asBoolean(false)) return;
        var id=java.util.UUID.fromString(field(options,"value"));
        var file=media.file(task.mainId(),id).orElseThrow(()->new IllegalArgumentException("MISSING_ARTIFACT"));
        require(com.linkmind.Sha256.hex(file.payload()).equals(field(options,"sha256")),"ARTIFACT_CHANGED");
        var upload=client.upload(account,field(options,"fileName"),"png".equals(file.kind())?"image/png":"application/octet-stream",file.payload());
        request.body().remove("artifactId");
        request.body().put("sourceId",field(upload,"id"));
    }

    record Request(String path, ObjectNode body) {}

    Request reply(String account, WechatMessage original, String style, String text) {
        var body=json.createObjectNode().put("threadId",original.thread()).put("text",text);
        if ("QUOTE".equals(style) || "QUOTE_AND_MENTION".equals(style)) {
            require(!original.serverId().isBlank(),"QUOTE_UNAVAILABLE");
            body.putObject("quote").put("messageId",original.id()).put("serverId",original.serverId());
        }
        if ("MENTION".equals(style) || "QUOTE_AND_MENTION".equals(style)) {
            require(original.kind().equals("group"),"MENTIONS_REQUIRE_GROUP");
            memberName(account,original.thread(),original.sender());
            body.putObject("mentions").putArray("userIds").add(original.sender());
        }
        return new Request("/sends",body);
    }

    Request privateReply(String destination,String text) {
        return new Request("/sends",json.createObjectNode().put("threadId",destination).put("text",text));
    }

    boolean memberPresent(String account,String target,String id) {
        var lookup=client.read(account,"/groups/"+segment(target)+"/members/"+segment(id));
        return present(lookup,target,id);
    }

    private static boolean present(JsonNode lookup,String target,String id) {
        return "present".equals(field(lookup,"state")) && target.equals(field(lookup,"groupId"))
                && id.equals(field(lookup.path("member"),"id"));
    }

    private String memberName(String account,String target,String id) {
        var lookup=client.read(account,"/groups/"+segment(target)+"/members/"+segment(id));
        var user=lookup.path("member");
        require(present(lookup,target,id),"MEMBER_CHANGED");
        // Never publish the owner's private contact remark.
        return field(user,"mentionName").isBlank() ? id : field(user,"mentionName");
    }

    Request prepare(String account, Notice task) {
        return prepare(account, task.threadId(), task.kind(), task.output(), task.mode().equals("EXACT"),
                json.readTree(task.composition()));
    }

    Request prepare(String account, String target, String conversationKind, String text, boolean exact, JsonNode options) {
        String kind=options.path("kind").asString("TEXT");
        String value=field(options,"value");
        JsonNode group=null;
        if ("group".equals(conversationKind)) {
            group=client.read(account,"/groups/"+segment(target));
            require(target.equals(field(group,"id")) && group.path("isInGroup").isBoolean()
                    && group.get("isInGroup").asBoolean(),"NOT_IN_GROUP");
        } else {
            require("direct".equals(conversationKind) && WechatMessage.friend(target,
                    client.read(account,"/contacts/"+segment(target))),"NOT_A_FRIEND");
        }
        var body=json.createObjectNode().put("threadId",target);
        switch (kind) {
            case "TEXT" -> {
                body.put("text",text);
                if (options.hasNonNull("replyTo")) {
                    var original=checked(account,target,field(options,"replyTo"),options);
                    require(!field(original,"serverId").isBlank(),"QUOTE_UNAVAILABLE");
                    body.putObject("quote").put("messageId",field(original,"id")).put("serverId",field(original,"serverId"));
                }
                if (options.has("mentions")) {
                    require(group!=null,"MENTIONS_REQUIRE_GROUP");
                    var names=new ArrayList<String>();
                    boolean all=false;
                    for (var member:options.get("mentions")) {
                        var id=member.asString();
                        if (id.equals("*")) {
                            require(group.path("canMentionAll").isBoolean() && group.get("canMentionAll").asBoolean(),"MENTION_ALL_DENIED");
                            all=true;
                            continue;
                        }
                        names.add(memberName(account,target,id));
                    }
                    mentions(body,options.get("mentions"),names,all,exact);
                }
                int limit=body.has("quote") ? 16384 : 65536;
                require(field(body,"text").getBytes(StandardCharsets.UTF_8).length<=limit,"MESSAGE_TOO_LONG");
            }
            case "FORWARD","COMBINE" -> {
                String source=field(options,"sourceThread");
                var packet=json.createObjectNode().put("destination",target).put("sourceThreadId",source)
                        .put("mode","COMBINE".equals(kind) ? "combine" : "separate");
                var ids=packet.putArray("messageIds");
                for (var item:options.path("sources")) {
                    checked(account,source,field(item,"id"),item);
                    ids.add(field(item,"id"));
                }
                require(!ids.isEmpty(),"EMPTY_FORWARD");
                return new Request("/forwards",packet);
            }
            case "FAVORITE" -> {
                var source=options.path("sources").path(0);
                require(target.equals(field(options,"sourceThread")) && options.path("sources").size()==1,"INVALID_SOURCE");
                var row=checked(account,target,field(source,"id"),source);
                require(WechatArchive.actions(row).contains("favorite"),"FAVORITE_UNAVAILABLE");
                return new Request("/favorites",json.createObjectNode().put("messageId",field(row,"id")));
            }
            case "RECALL" -> {
                var original=options.path("sources").path(0);
                var row=checked(account,target,field(original,"id"),original);
                require("outgoing".equals(field(row,"direction")) && !field(row,"serverId").isBlank(),"RECALL_UNAVAILABLE");
                return new Request("/messages/"+segment(field(row,"id"))+"/recall",
                        json.createObjectNode().put("serverId",field(row,"serverId")));
            }
            case "MARK_READ" -> {
                var thread=client.read(account,"/threads/"+segment(target));
                require(target.equals(field(thread,"id")) && value.equals(field(thread,"readStateVersion")),"READ_STATE_CHANGED");
                return new Request("/threads/"+segment(target)+"/read-state",json.createObjectNode().put("expectedVersion",value));
            }
            case "SHARE" -> body.put("kind","share").put("title",field(options,"title")).put("url",value);
            case "CONTACT" -> body.put("kind","contact_card").put("contactId",value);
            case "STICKER" -> body.put("kind","sticker").putObject("source").put("kind","saved").put("stickerId",value);
            case "IMAGE","VOICE","FILE","VIDEO" -> {
                body.put("kind",kind.toLowerCase(java.util.Locale.ROOT));
                if (options.path("generated").asBoolean(false)) body.put("artifactId",value);
                else {
                    require(!field(options,"sourceId").isBlank(),"UPLOAD_UNAVAILABLE");
                    body.put("sourceId",field(options,"sourceId"));
                }
            }
            default -> throw new IllegalArgumentException("UNSUPPORTED_ACTION");
        }
        return new Request("/sends",body);
    }

    private JsonNode checked(String account,String thread,String id,JsonNode expected) {
        var row=client.read(account,"/messages/"+segment(id));
        require(!id.isBlank() && id.equals(field(row,"id")) && thread.equals(field(row,"threadId"))
                && WechatArchive.usable(row) && (!row.hasNonNull("accountId") || account.equals(field(row,"accountId")))
                && field(expected,"fingerprint").equals(WechatArchive.fingerprint(row)),"SOURCE_CHANGED");
        if (expected.has("manual")) {
            require(WechatArchive.actions(row).contains(field(expected,"manual")),"ACTION_UNAVAILABLE");
            return row;
        }
        require(field(expected,"serverId").equals(field(row,"serverId"))
                && field(expected,"author").equals(field(row,"senderId"))
                && field(row,"body").startsWith(field(expected,"preview")),"SOURCE_CHANGED");
        return row;
    }

    static void mentions(ObjectNode body,JsonNode ids,List<String> names,boolean all,boolean exact) {
        var mentions=body.putObject("mentions");
        if (all) {
            require(!exact,"EXACT_MENTION_FORMAT");
            mentions.put("all",true);
            return;
        }
        require(ids.size()==names.size() && !names.isEmpty(),"INVALID_MENTIONS");
        mentions.set("userIds",ids);
        // Inline placement is computed in Java UTF-16 code units, never by the model.
        String original=field(body,"text");
        String text=original;
        var positions=mentions.putArray("positions");
        for (int i=0;i<names.size();i++) {
            String token="@"+names.get(i);
            int start=text.indexOf(token+"\u2005");
            if (start<0 && !exact) {
                start=text.indexOf(token+" ");
                if (start>=0) text=text.substring(0,start)+token+"\u2005"+text.substring(start+token.length()+1);
            }
            if (start<0 || names.indexOf(names.get(i))!=i) {
                require(!exact,"EXACT_MENTION_FORMAT");
                mentions.remove("positions"); // Native prefix, all IDs retained.
                return;
            }
            positions.addObject().put("index",i).put("start",start).put("end",start+token.length()+1);
        }
        body.put("text",text);
    }

    JsonNode poll(String account,Notice task) {
        String kind=json.readTree(task.composition()).path("kind").asString("TEXT");
        if ("VOICE".equals(kind) && task.sendId()!=null) return client.read(account,"/media-jobs/"+segment(task.sendId()));
        // Favorites have no idempotency lookup. Never POST again after an uncertain response.
        if ("FAVORITE".equals(kind)) return json.createObjectNode();
        if ("MARK_READ".equals(kind)) return client.read(account,"/threads/"+segment(task.threadId()));
        if (Set.of("COMBINE","FORWARD").contains(kind)) return client.read(account,"/forwards/by-idempotency-key?key="+task.id());
        if ("RECALL".equals(kind)) {
            if (task.sendId()==null) return json.createObjectNode();
            return client.read(account,"/account-operations/"+segment(task.sendId()));
        }
        return client.read(account,"/sends/by-idempotency-key?key="+task.id());
    }

    DeliveryReceipt result(String account,Notice task,JsonNode response) {
        return result(account, task.threadId(), json.readTree(task.composition()), task.sendId(), response);
    }

    DeliveryReceipt result(String account, String target, JsonNode options, String priorSend, JsonNode response) {
        String kind=options.path("kind").asString("TEXT");
        String state=field(response,"state"), id=field(response,"id");
        var unknown=DeliveryReceipt.UNKNOWN;
        if ("VOICE".equals(kind)) return WechatVoiceReceipt.check(client,json,account,target,
                field(options,"sourceId"),priorSend,response,options.path("evidence"));
        if (response.hasNonNull("accountId") && !account.equals(field(response,"accountId"))) return unknown;
        if ("FAVORITE".equals(kind)) {
            String outcome=field(response,"outcome");
            String result=switch (outcome) {
                case "applied" -> "ACCEPTED";
                case "refused" -> "FAILED";
                default -> "UNKNOWN";
            };
            return new DeliveryReceipt(result,null,null,json.createObjectNode().put("remoteOutcome",outcome).toString());
        }
        if ("MARK_READ".equals(kind)) {
            // A successful local read projection and a receipt on the phone are separate facts.
            if (target.equals(field(response,"threadId")) && "thread".equals(field(response,"readScope"))
                    && !field(response,"version").isBlank()) {
                var proof=json.createObjectNode().put("localRead",true)
                        .put("phoneReceipt",response.path("phoneReceiptSent").asBoolean(false));
                return new DeliveryReceipt("ACCEPTED",null,null,proof.toString());
            }
            boolean confirmed=id.equals(target) && response.path("unreadCount").asInt(-1)==0
                    && !field(response,"readStateVersion").isBlank()
                    && !field(response,"readStateVersion").equals(field(options,"value"));
            return confirmed ? new DeliveryReceipt("ACCEPTED",null,null,"{\"localRead\":true}") : unknown;
        }
        if (id.isBlank() || (priorSend!=null && !priorSend.equals(id))) return unknown;
        if (Set.of("FORWARD","COMBINE","RECALL").contains(kind)) {
            boolean recall="RECALL".equals(kind);
            String expected=recall ? "message_recall" : "message_forward";
            if (!expected.equals(field(response,"kind"))) return unknown;
            String status=switch (state) {
                case "queued","running" -> "DISPATCHED";
                case "succeeded" -> "ACCEPTED";
                case "failed" -> "FAILED";
                case "cancelled" -> "CANCELLED";
                default -> "UNKNOWN";
            };
            var data=response.path("result");
            if (data.isMissingNode() || data.isEmpty()) return new DeliveryReceipt(
                    status.equals("ACCEPTED") ? "UNKNOWN" : status,id,null,null);
            var proof=json.createObjectNode().put("remoteOutcome",field(data,"remoteOutcome"));
            if (recall) {
                var source=options.path("sources").path(0);
                if (!target.equals(field(data,"threadId")) || !field(source,"id").equals(field(data,"messageId"))
                        || !field(source,"serverId").equals(field(data,"serverId"))) return unknown;
                if (status.equals("ACCEPTED") && !Set.of("accepted","confirmed").contains(field(data,"remoteOutcome")))
                    status="UNKNOWN";
            } else {
                var expectedIds=json.createArrayNode();
                for (var source:options.path("sources")) expectedIds.add(field(source,"id"));
                if (!target.equals(field(data,"destination"))
                        || !field(options,"sourceThread").equals(field(data,"sourceThreadId"))
                        || !expectedIds.equals(data.path("messageIds"))
                        || !("COMBINE".equals(kind) ? "combine" : "separate").equals(field(data,"mode"))) return unknown;
                var accepted=json.createArrayNode();
                var steps=proof.putArray("items");
                for (var step:data.path("items")) {
                    var item=steps.addObject().put("index",step.path("index").asInt(-1)).put("state",field(step,"state"))
                            .put("serverId",field(step,"serverId")).put("errorCode",field(step,"errorCode"));
                    item.set("sourceMessageIds",step.path("sourceMessageIds"));
                    if ("accepted".equals(field(step,"state")) && !field(step,"serverId").isBlank())
                        for (var source:step.path("sourceMessageIds")) accepted.add(source.asString());
                }
                boolean partial=data.path("partial").asBoolean(false);
                proof.put("partial",partial);
                if (partial || (status.equals("ACCEPTED") && (!accepted.equals(expectedIds)
                        || !"accepted".equals(field(data,"remoteOutcome"))))) status="UNKNOWN";
            }
            return new DeliveryReceipt(status,id,null,proof.toString());
        }
        if (target.equals(field(response,"threadId"))) {
            response=json.createObjectNode().put("id",id).put("destination",target)
                    .put("accountId",field(response,"accountId")).put("state",state.equals("running") ? "submitting" : state).put("serverId",field(response,"serverMessageId"));
        }
        return WechatChannel.receiptFor(account,target,priorSend,response);
    }

    private static void require(boolean valid,String message) {
        if (!valid) throw new IllegalArgumentException(message);
    }
}
