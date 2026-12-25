package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.context.ConversationContext;
import com.linkmind.conversation.notice.NoticeTools;
import com.linkmind.model.ModelClient.Definition;
import com.linkmind.conversation.session.Session.Message;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn.ToolProgress;
import com.linkmind.conversation.turn.TurnJournal;
import com.linkmind.model.ModelDisclosure;
import com.linkmind.finance.data.source.Access;
import com.linkmind.finance.data.source.SourceRights;
import com.linkmind.finance.data.source.SourceGap;
import org.apache.ibatis.annotations.*;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.*;

@Component
record ResearchContext(ResearchContext.Ledger ledger, ObjectMapper json, ResearchArchive archive, SourceRights rights) implements ConversationContext.Protection {
    static final Set<String> REASONS = Set.of("RESEARCH_UNAVAILABLE", "RESEARCH_CONFLICT", "RESEARCH_INVALID", "RESEARCH_AMBIGUOUS",
            "SOURCE_UNAVAILABLE", "TOOL_ARGUMENTS", "TOOL_ACCESS_CHANGED", "REQUIRES_SOLE_CALL", "NEW_INPUT");

    @Bean TurnJournal.ProtectedTool researchRead() {
        return new TurnJournal.ProtectedTool("read_research", REASONS);
    }

    @Bean TurnJournal.ProtectedTool researchWrite() {
        return new TurnJournal.ProtectedTool("save_research", REASONS);
    }

    public String instructions(Scope scope, Optional<ConversationContext.Assignment> worker) {
        if (worker.isPresent() || !scope.webOwner() || !scope.allowed() || !guards(scope)) return "";
        return """
                Local research and figures remain on the owner's device-facing view. Use only the fields actually
                returned for this request. Never reconstruct hidden rows, infer consent, or transcribe projections
                into another tool. Share only on a separate explicit owner request for a selected result. Use
                the named destination and exact reviewed proposal. Never ask for a private table to be pasted.
                """;
    }

    public boolean guards(Scope scope) {
        return scope.webOwner() && ledger.guarded(scope.turn().turnId());
    }

    @Override public boolean available(Scope scope, Definition tool) {
        // A name alone cannot distinguish the ordinary send schema from target-only review.
        if (("find_conversations".equals(tool.name()) || "propose_message".equals(tool.name()))
                && !NoticeTools.reviewOnly(tool)) return false;
        return available(scope,tool.name());
    }

    public boolean available(Scope scope, String tool) {
        if (!scope.webOwner() || !scope.allowed()) return false;
        // Directory discovery and proposal only. NoticeAuthority still requires the exact projection,
        // destination, independent delivery grant and owner review for the selected message.
        if ("find_conversations".equals(tool) || "propose_message".equals(tool))
            return ledger.selected(scope.owner(),scope.conversationId(),scope.turn().turnId());
        // These operations consume only local references. Web search, generic connectors, command
        // execution, delegation and memory writes cannot become a second destination for a receipt.
        return Set.of("read_research","save_research","research_method","financial_analysis","portfolio_scenario",
                "read_financial_evidence","resolve_instrument")
                .contains(tool);
    }

    public boolean protects(String tool, int version) {
        return switch (tool) {
            case "save_research", "read_research", "financial_data", "read_financial_evidence", "portfolio_scenario" -> true;
            case "financial_analysis" -> version >= 2;
            default -> false;
        };
    }

    public List<Message> visible(Scope scope, List<Message> history) {
        if (history.isEmpty()) return history;
        var excluded = ledger.excluded(scope.conversationId(), scope.webOwner() && scope.allowed());
        if (excluded.isEmpty()) return history;
        return history.stream().filter(m -> !excluded.contains(m.id())).toList();
    }

    public ToolProgress project(Step step, ToolProgress raw) {
        var scope = step.audience().scope();
        if (!scope.webOwner() || !scope.allowed() || !scope.turn().turnId().equals(raw.turnId()))
            return new ToolProgress(raw.operationId(), raw.turnId(), raw.step(), raw.tool(), "SKIPPED", "TOOL_ACCESS_CHANGED", null);
        String reason = raw.reason() == null || REASONS.contains(raw.reason()) || SourceGap.CODES.contains(raw.reason()) ? raw.reason() : "MATERIAL_UNAVAILABLE";
        String state = switch (raw.state()) {
            case "SUCCEEDED", "FAILED", "SKIPPED" -> raw.state();
            default -> "UNKNOWN";
        };
        // Reconstruct; never forward a provider-defined map, image or error. Archive metadata is
        // supplied by the local handler only, after ToolExecution has settled a status-only receipt.
        JsonNode safe = null;
        if (("read_research".equals(raw.tool()) || "save_research".equals(raw.tool())) && raw.receipt() != null
                && ("SUCCEEDED".equals(state) || "RESEARCH_CONFLICT".equals(reason))) {
            try {
                safe = identifiers(scope,raw);
            } catch (IllegalArgumentException denied) {
                state = "SKIPPED";
                reason = "TOOL_ACCESS_CHANGED";
            }
        }
        return new ToolProgress(raw.operationId(), raw.turnId(), raw.step(), raw.tool(), state, reason, safe);
    }

    public boolean current(Scope scope, ToolProgress projected) {
        try {
            return projected.receipt() == null || projected.receipt().equals(identifiers(scope,projected));
        } catch (IllegalArgumentException denied) {
            return false;
        }
    }

    private JsonNode identifiers(Scope scope, ToolProgress progress) {
        var receipt = progress.receipt();
        var origin = archive.origin(scope.turn(),progress.operationId());
        if (!scope.allowed() || !scope.webOwner() || origin.originGrantVersion() != scope.grantVersion()) return null;
        var result = json.createObjectNode();
        var revisions = result.putArray("revisions");
        for (var item : receipt.path("revisions")) {
            if (revisions.size() >= 10 || !item.path("rev").isInt() || item.get("rev").asInt() < 1) break;
            var value = item.path("researchId").asString("");
            if (!uuid(value)) continue;
            var page = archive.open(origin,UUID.fromString(value),item.get("rev").asInt(),null);
            if (page.isEmpty() || page.get().visible().isEmpty()) continue;
            var row = revisions.addObject().put("researchId", value).put("rev", item.get("rev").asInt());
            var ids = row.putArray("claimIds");
            page.get().ids().forEach(id -> ids.add(id.toString()));
            var allowed = observations(scope,page.get());
            if (!allowed.isEmpty()) row.set("observations",allowed);
        }
        if (receipt.path("nextOffset").isInt()) {
            int next = receipt.path("nextOffset").asInt();
            if (next >= 0 && next <= 1000) result.put("nextOffset", next);
        }
        return result;
    }

    /** A per-endpoint MODEL grant can expose a bounded numeric field. Never infer it from display
     * or a provider name. Private imports, statements, documents and generated hypotheses stay local. */
    private JsonNode observations(Scope scope, ResearchArchive.Page page) {
        var result = json.createArrayNode();
        var endpoint = URI.create(scope.turn().settings().url());
        if (!"https".equals(endpoint.getScheme()) || endpoint.getHost() == null || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null) return result;
        var grants = page.checked().facts().values().stream().map(f -> f.rightsRef()).distinct().toList();
        if (grants.isEmpty()) return result;
        var allowed = new HashSet<UUID>();
        for (var grant : rights.db().currentBatch(scope.owner(),grants)) {
            var policy = rights.policy(grant);
            if (policy.permits(Access.Purpose.MODEL,endpoint.toASCIIString())
                    && policy.permits(Access.Purpose.RETAIN_RAW,Access.OWNER_WEB)) allowed.add(grant.id());
        }
        for (var claim : page.visible()) {
            if (claim.kind() != Research.Kind.fact || result.size() >= 16) continue;
            var fact = page.checked().facts().get(claim.evidence().getFirst().fact());
            if (fact.value() == null || !allowed.contains(fact.rightsRef()) || fact.time().privateImport()
                    || !fact.quality().flags().isEmpty() || !fact.conversions().isEmpty() || !fact.checks().isEmpty()) continue;
            result.addObject().put("claimId",claim.id().toString()).put("metric",fact.metric()).put("value",fact.value())
                    .put("currency",fact.currency()).put("unit",fact.unit()).put("periodEnd",fact.period().end().toString())
                    .put("basis",fact.period().basis());
        }
        return result;
    }

    private static boolean uuid(String value) {
        try { return value.length() == 36 && UUID.fromString(value).toString().equals(value); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    public boolean allow(Step step, URI destination, ModelDisclosure.Manifest sent) {
        var scope = step.audience().scope();
        var turn = scope.turn();
        if (!scope.webOwner() || !scope.allowed() || sent.images() != 0
                || !URI.create(turn.settings().url()).equals(destination)
                || !turn.settings().protocol().name().equals(sent.protocol())) return false;
        for (var receipt : sent.receipts())
            if (!step.operations().contains(receipt.operationId())) return false;
        return ledger.dispatched(scope.owner(), turn.turnId(), step.number(), scope.grantVersion(),
                sent.protocol(), sent.messages(), json.writeValueAsString(sent.receipts())) == 1;
    }

    public String summary(Step call) {
        // The final binding, if any, replaces this neutral fallback under the same conversation lock.
        var turn = call.audience().scope().turn();
        if (ledger.pendingReview(turn.owner(),turn.turnId())) return "分享草稿已提交本人审核，尚未发送。";
        var reason=ledger.lastReason(turn.turnId()).orElse("");
        if (SourceGap.CODES.contains(reason)) return SourceGap.valueOf(reason).message;
        return switch (reason) {
            case "SHARE_NOT_AUTHORIZED" -> "LinkMind 未能确认所选结果对指定收件人的分享授权，未提交到渠道。";
            case "RESEARCH_AMBIGUOUS" -> "找到多份研究，请用主题或选中的原结果指定一份。";
            case "RESEARCH_CONFLICT" -> "档案已有新版本，请核对变更后再提交。";
            case "RESEARCH_INVALID", "TOOL_ARGUMENTS" -> "这次没有保存。请核对论点、依据及复查条件。";
            case "RESEARCH_UNAVAILABLE", "SOURCE_UNAVAILABLE", "TOOL_ACCESS_CHANGED" -> "所选版本或来源当前不可用，无法核实。";
            default -> "本次没有可核验的展示结果。请确认所选资料、版本和用途。";
        };
    }

    @Mapper
    interface Ledger {
        @Select("""
                SELECT EXISTS(SELECT FROM conversation_result_selection s
                    JOIN conversation_web_input w ON w.owner_id=s.owner_id AND w.message_id=s.message_id
                    JOIN conversation_message m ON m.id=w.message_id AND m.conversation_id=w.conversation_id
                    JOIN conversation_result r ON r.owner_id=s.owner_id AND r.result_id=s.result_id
                    WHERE s.owner_id=#{owner} AND m.turn_id=#{turn} AND m.conversation_id=#{conversation}
                      AND m.role='user' AND s.dataset IS NULL AND r.conversation_id=m.conversation_id
                      AND r.provider IN ('research','calculation') AND r.privacy_ref IS NULL AND s.rev=r.head_rev
                      AND w.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex')
                      AND NOT EXISTS(SELECT FROM conversation_message later WHERE later.turn_id=m.turn_id
                          AND later.role='user' AND later.sequence>m.sequence)
                      AND r.expires_at>statement_timestamp()
                      AND NOT EXISTS(SELECT FROM finance_private_binding b JOIN conversation_message x ON x.id=b.message_id
                          WHERE x.turn_id=m.turn_id))
                """)
        boolean selected(String owner, UUID conversation, UUID turn);

        @Select("""
                SELECT EXISTS(SELECT FROM conversation_notice n
                    JOIN conversation_tool_call op ON op.operation_id=n.id AND op.turn_id=n.source_turn
                    WHERE n.owner_id=#{owner} AND n.source_turn=#{turn} AND n.state='REVIEW'
                      AND n.mode='EXACT' AND op.tool='propose_message' AND op.state='SUCCEEDED')
                """)
        boolean pendingReview(String owner, UUID turn);

        @Select("SELECT EXISTS(SELECT FROM finance_guarded_turn WHERE turn_id=#{turn})")
        boolean guarded(UUID turn);

        @Select("""
                SELECT m.id FROM conversation_message m
                LEFT JOIN conversation_message seed ON seed.id=m.fork_source_id
                WHERE m.conversation_id=#{conversation} AND
                    ((NOT #{web} AND EXISTS(SELECT FROM finance_guarded_turn WHERE turn_id=m.turn_id))
                      OR (seed.id IS NOT NULL AND EXISTS(SELECT FROM finance_guarded_turn WHERE turn_id=seed.turn_id)))
                """)
        Set<UUID> excluded(UUID conversation, boolean web);

        @Select("""
                SELECT reason FROM conversation_tool_call WHERE turn_id=#{turn} AND state IN ('FAILED','SKIPPED')
                ORDER BY step DESC, batch_index DESC LIMIT 1
                """)
        Optional<String> lastReason(UUID turn);

        @Insert("""
                INSERT INTO finance_model_dispatch(owner_id,turn_id,step,protocol,message_count,image_count,fields)
                SELECT c.owner_id,t.id,mc.sequence,#{protocol},#{messages},0,#{fields}::jsonb
                FROM conversation_turn t JOIN conversation_available c ON c.id=t.conversation_id
                JOIN conversation_model_call mc ON mc.turn_id=t.id AND mc.sequence=#{step}
                LEFT JOIN assistant_preferences p ON p.owner_id=c.owner_id
                WHERE t.id=#{turn} AND t.state='RUNNING' AND c.owner_id=#{owner} AND c.entry IN ('MAIN','CHAT')
                  AND c.fixture_tools_allowed AND c.fixture_tools_version=#{version}
                  AND t.assistant_generation=coalesce(p.generation,1)
                  AND (c.entry='CHAT' OR NOT coalesce(p.paused OR p.deleted,false))
                  AND NOT EXISTS (SELECT FROM channel_owner_entry WHERE turn_id=t.id)
                  AND NOT EXISTS (SELECT FROM channel_thread WHERE owner_conversation_id=c.id)
                  AND EXISTS (SELECT FROM finance_guarded_turn WHERE turn_id=t.id)
                ON CONFLICT DO NOTHING
                """)
        int dispatched(String owner, UUID turn, int step, long version, String protocol, int messages, String fields);
    }
}
