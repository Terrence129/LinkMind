package com.linkmind.conversation.channel;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.notice.NoticeMapper;
import com.linkmind.conversation.session.Session;
import com.linkmind.conversation.tool.LocalTool;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.model.ModelClient.Definition;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

/** Owner-side selection. Never send an instruction, relationship assessment or private profile to a visitor. */
@Component
record Reception(ChannelMapper channel, NoticeMapper notices, Instructions instructions, ObjectMapper json) implements LocalTool {
    public Definition definition() {
        return new Definition("set_reception", """
                Set or replace ongoing reception for one target from find_conversations in this private request.
                Quote the owner's delegation including the target name as instruction. For share select only necessary
                exact excerpts of that instruction or complete fields from memory_search/get this turn. Keep limits
                and negation. Do not include private reasons or instructions.
                [] limits contact and personal updates. null withdraws this arrangement. No message is sent.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"required":["target","instruction","share"],
                 "properties":{"target":{"type":"string"},"instruction":{"type":"string"},
                   "share":{"type":["array","null"],"items":{"type":"string"}}}}
                """),1);
    }

    public boolean available(Scope scope) {
        return "MAIN".equals(scope.entry()) && !channel.privateContinuation(scope.turn().turnId())
                && notices.directInput(scope.turn().turnId(),null)
                && channel.connections(scope.owner()).stream().anyMatch(ChannelMapper.Connection::enabled);
    }

    public void lockResource(String owner) { channel.lockConnections(owner); }

    public Outcome execute(Scope scope,Turn turn,int step,UUID operation,JsonNode args) {
        var invalid=new Outcome("SKIPPED","RECEPTION_EVIDENCE_REQUIRED",null);
        UUID target;
        try { target=UUID.fromString(args.path("target").asString("")); }
        catch (IllegalArgumentException e) { return invalid; }
        String instruction=args.path("instruction").asString("");
        var share=args.path("share");
        if (args.size()!=3 || !Session.validText(instruction,4000) || !(share.isNull() || share.isArray()) || share.size()>12)
            return invalid;
        for (var part:share)
            if (!part.isString() || !Session.validText(part.asString(),500)) return invalid;
        var thread=channel.ownedThread(scope.owner(),target).orElse(null);
        if (thread==null || !instruction.contains(thread.title())
                || instructions.replace(scope.owner(),turn.turnId(),operation,target,instruction,share.toString())!=1) return invalid;
        notices.invalidate(target);
        channel.cancelPending(thread.connectionId(),thread.threadId());
        return new Outcome("SUCCEEDED",null,json.createObjectNode().put("target",target.toString())
                .put("status",share.isNull() ? "REVOKED" : share.isEmpty() ? "LIMITED" : "ACTIVE"));
    }

    @Mapper
    interface Instructions {
        @Update("""
            WITH prior AS MATERIALIZED (
              SELECT DISTINCT f.item_id,f.revision,f.value
              FROM conversation_tool_call t CROSS JOIN LATERAL jsonb_array_elements(t.receipt->'revisions') x
              JOIN channel_reception_field f ON f.owner_id=#{owner} AND f.item_id=(x->>'itemId')::uuid
                AND f.revision=(x->>'revision')::int
              WHERE t.turn_id=#{turn} AND t.tool IN ('memory_search','memory_get') AND t.state='SUCCEEDED'
                AND strpos(#{instruction},f.value)=0 AND jsonb_exists(#{share}::jsonb,f.value)
                AND EXISTS (SELECT FROM jsonb_each_text(x->'fields') a WHERE a.value=f.value)
            )
            UPDATE channel_resource h SET guidance_revision=h.guidance_revision+1,
              reception=CASE WHEN #{share}::jsonb<>'null'::jsonb THEN jsonb_build_object(
                'operation',#{operation}::uuid,'revision',h.guidance_revision+1,'source',s.source_id,
                'version',s.source_version,'accountId',c.account_id,'accountVersion',c.version,'share',#{share}::jsonb,
                'prior',coalesce((SELECT jsonb_agg(p) FROM prior p),'[]'::jsonb)) END
            FROM channel_route c, memory_user_source s
            WHERE h.conversation_id=#{target} AND h.connection_id=c.id AND h.available AND h.owner_id=#{owner}
              AND c.enabled AND c.receive_replies AND c.owner_id=h.owner_id AND s.owner_id=h.owner_id AND s.turn_id=#{turn}
              AND strpos(s.original,#{instruction})>0
              AND NOT EXISTS (SELECT FROM memory_source_exclusion x WHERE x.owner_id=s.owner_id AND x.source_id=s.source_id)
              AND NOT EXISTS (SELECT FROM jsonb_array_elements_text(nullif(#{share}::jsonb,'null'::jsonb)) part
                  WHERE strpos(#{instruction},part)=0 AND (SELECT count(*) FROM prior p WHERE p.value=part)<>1)
              AND NOT EXISTS (SELECT FROM channel_owner_link l WHERE l.connection_id=c.id AND l.thread_id=h.thread_id)
              AND (strpos(#{instruction},h.conversation_id::text)>0 OR NOT EXISTS (
                SELECT FROM channel_thread other JOIN channel_route a ON a.id=other.connection_id
                WHERE a.enabled AND a.receive_replies AND other.available AND other.owner_id=h.owner_id
                  AND lower(other.title)=lower(h.title) AND other.conversation_id<>h.conversation_id
                  AND (a.label=c.label OR strpos(#{instruction},c.label)=0)))
              AND EXISTS (SELECT FROM conversation_tool_call t
                CROSS JOIN LATERAL jsonb_array_elements(t.receipt->'conversations') d
                WHERE t.turn_id=#{turn} AND t.tool='find_conversations' AND t.state='SUCCEEDED'
                  AND d->>'target'=h.conversation_id::text AND d->>'title'=h.title AND d->>'threadId'=h.thread_id
                  AND d->>'receptionRevision'=h.guidance_revision::text AND d->>'kind'=h.kind AND d->>'application'=c.label)
            """)
        int replace(String owner,UUID turn,UUID operation,UUID target,String instruction,String share);
    }
}
