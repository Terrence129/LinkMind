package com.linkmind.conversation.memory;

import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Only arguments describing the request are exposed. Identity and execution IDs belong to the server. */
@Component
public class MemoryTools {
    public static final String VERBATIM_TOOL = "reply_with_source_passage";
    private final Definition verbatim;
    private final List<Definition> tools;
    private final ObjectMapper json;
    public static final Set<String> EVIDENCE_READS = Set.of("memory_search", "memory_get", "memory_list");
    public static final Set<String> READS = Set.of("memory_search", "memory_get", "memory_list", "memory_list_grants", "memory_import_status");

    public MemoryTools(ObjectMapper json) {
        this.json = json;
        this.verbatim = new Definition(VERBATIM_TOOL,
                "Return exactly one unedited passage, alone. For a retrieved value use its itemId, revision, sourceId, "
                + "passage and applicable date, with empty boundaries. For user text leave itemId, revision and asOf null. "
                + "Exclude presentation delimiters. Write any edited answer normally.",
                json.readTree("""
                    {"type":"object","properties":{
                      "asOf":{"type":["string","null"],"description":"ISO local date the delivered value must apply to. Null for a user-message passage."},"itemId":{"type":["string","null"]},"revision":{"type":["integer","null"]},"sourceId":{"type":["string","null"],"description":"Source UUID from the selected revision, or the current user message UUID (null for the sole input)."},
                      "passage":{"type":["string","null"],"description":"For a retrieved revision, copy the required value exactly from its statement or fields. For a user message, copy the requested text excluding presentation delimiters, or use null with boundaries for a long passage."},
                      "before":{"type":"string","description":"Unique literal text immediately BEFORE the requested passage, including an opening delimiter if it only presents the passage. Empty for a retrieved value or the start of a message."},
                      "after":{"type":"string","description":"Unique literal text immediately AFTER the passage, including a closing delimiter if it only presents the passage. Empty for a retrieved value or the end of a message."}},
                     "required":["itemId","revision","asOf","sourceId","passage","before","after"],"additionalProperties":false}
                    """),1);

        tools = List.of(
            tool("memory_search", "Recall a missing fact using likely source wording. Topics aid navigation only. "
                + "Use targetPeriod for applicability on each lookup. Query text alone cannot select revisions.",
                "query", "fallbackQuery", "subject", "namedSubject", "scopeBasis", "kind", "targetPeriod"),
            tool("memory_get", "Read an item by itemId, or read a history passage by sourceId and quote. "
                + "To resolve a reference in a passage, read the neighboring fragment of the same sourceId and sourceVersion by ordinal, with quote null. For more of a long passage use nextOffset.",
                "itemId", "sourceId", "quote", "sourceVersion", "fragment", "offset", "targetPeriod"),
            tool("memory_list", "Inventory current saved memories across topics, up to 12 per page. "
                + "For a complete list follow nextAfterItemId until absent, or disclose partial results and cursor.",
                "afterItemId"),
            tool("memory_import", "Start an asynchronous import when the user expressly asks you to save a supplied document, notes, or several facts for future use. Select the current user message containing the complete material. Call this tool by itself, without writing an acknowledgement first. Its committed receipt is delivered directly. Do not call individual save tools for the same material.", "sourceId"),
            tool("memory_import_status", "Read the actual progress and committed results of a memory import. Use a known importId or null to inspect recent imports. Call alone to display progress directly, or use the receipt in your answer when the user asks about specific entries.", "importId"),
            tool("memory_import_stop", "Stop a memory import on the user's request. Use the known importId, or null if only one import is active. Previously committed results remain. Call this tool by itself, without an acknowledgement first.", "importId"),
            tool("memory_save", "Save one independent fact with its scope, uncertainty, and exact supporting quote from the current source.",
                "relationship", "statement", "sourceId", "quote", "subject", "subjectMention", "validFrom", "validUntil", "fields"),
            tool("memory_revise", "Apply a correction the user requests to an existing memory, using its current revision and the user’s supporting quotation. "
                + "For the same fact, state its replacement and effective start. Earlier values stay in history. Set validUntil only when the replacement itself ends and the preceding value should resume.", "itemId","expectedRevision","statement","sourceId","quote","subject","subjectMention","validFrom","validUntil","fields"),
            tool("memory_support", "Add independent evidence to the current revision when the user corroborates an existing fact. "
                + "Cite an exact quote from one current user passage.", "itemId", "expectedRevision", "sourceId", "quote"),
            tool("memory_forget", "Forget a whole item, including all revisions, using its itemId from a memory lookup or dateChoices. No date is needed. For a single history passage, use its sourceId and exact quote.",
                "itemId","sourceId","quote"),
            tool("memory_grant", "Authorize use of one shareable field for a verified audience under the user's instruction. Continuous grants cover later revisions of that field.",
                "itemId","expectedRevision","audienceId","field","continuous","sourceId","quote","purpose","expiresAt"),
            tool("memory_revoke", "Withdraw an existing usage grant at the user's request using the grantId from memory_list_grants or a grant receipt.", "grantId","sourceId","quote"),
            tool("memory_list_grants", "Find current permissions by listing the owner's grants. All filters may be null. Returns reader names, purposes and grant IDs for revocation. Use nextAfterGrantId to continue.",
                "itemId","audienceId","afterGrantId"),
            tool("memory_revoke_source", "Withdraw an entire previously identified source from future memory use, including its evidence and usage grants.",
                "sourceId"));
    }

    public boolean handles(String name) {
        return tools.stream().anyMatch(tool -> tool.name().equals(name));
    }

    private Definition tool(String name, String description, String... keys) {
        return AgentTool.define(name, description, key -> property(name, key), keys);
    }

    private JsonNode property(String name, String key) {
        return switch (key) {
            case "statement" -> json.createObjectNode().put("type", "string").put("description", "One supported statement in the original speaker's language.");
            case "validFrom", "validUntil" -> optional("A quoted ISO date or offset timestamp. Use null when unspecified. A null start means today.");
            case "relationship" -> json.readTree("""
                    {"type":"string","enum":["independent","replacement","corroboration"],"description":"Independent creates a separate fact. Replacement and corroboration require the existing item and revision."}
                    """);
            case "subject" -> "memory_search".equals(name)
                    ? optional("Whose evidence is relevant? Owner or null for the user's own situation, preferences or tools, even within a named project. Other for someone else. Everyone for shared records, decisions or outcomes.",
                            "owner", "other", "everyone")
                    : optional("Whom the fact concerns, regardless of speaker. Other includes groups. Null for general or unclear.", "owner", "other");
            case "scopeBasis" -> optional("Exact words in the current request justifying a shared or other-person search, else null. A miss never broadens scope.");
            case "namedSubject" -> optional("Named person or group from the request. Null for self. Put other topics in query.");
            case "subjectMention" -> optional("Exact name, relationship or pronoun identifying the subject in the quote, else null.");
            case "fallbackQuery" -> optional("Different wording for the same gap if initial results lack support. Null if unnecessary.");
            case "afterItemId" -> optional("The nextAfterItemId returned by the previous memory_list call, or null to start.");
            case "targetPeriod" -> json.readTree("""
                    {"type":["object","null"],"properties":{"from":{"type":["string","null"]},"until":{"type":["string","null"]}},"additionalProperties":false,"required":["from","until"],"description":"ISO local dates [from, until), one day ends the next date. Both bounds null means now. Null object means unresolved. Filters validity for facts, occurrence for history."}
                    """);
            case "fields" -> json.readTree("""
                    {"type":["array","null"],"items":{"type":"object","properties":{"name":{"type":"string"},"text":{"type":"string"}},"additionalProperties":false,"required":["name","text"]},"description":"Optional independently shareable fields. Each text must be copied verbatim from the evidence quote."}
                    """);
            case "purpose" -> optional("Authorized use of this resource. Null follows its registered purpose.",
                    "draft", "group_reply", "work");
            case "expiresAt" -> optional("Exclusive authorization end in ISO date or timestamp form when the owner sets a limit.");
            case "kind" -> json.readTree("""
                    {"type":"string","enum":["all","revisions","history"]}
                    """);
            case "sourceId" -> optional("Current user message UUID, null for sole input. For history or forgetting use the returned source.");
            case "expectedRevision", "fragment", "offset" -> json.readTree("""
                    {"type":["integer","null"]}
                    """);
            case "continuous" -> json.readTree("""
                    {"type":["boolean","null"]}
                    """);
            default -> optional(null);
        };
    }

    private ObjectNode optional(String description, String... values) {
        var field = json.createObjectNode();
        field.putArray("type").add("string").add("null");
        if (values.length > 0) {
            var choices = field.putArray("enum");
            for (String value : values) choices.add(value);
            choices.addNull();
        }
        if (description != null) field.put("description", description);
        return field;
    }

    JsonNode arguments(String tool, JsonNode raw) {
        if (!raw.isObject()) return raw;
        ObjectNode args = ((ObjectNode) raw).deepCopy();
        for (String name : List.copyOf(args.propertyNames())) {
            if (!args.path(name).isNull()) continue;
            boolean personalDefault="memory_search".equals(tool) && "subject".equals(name);
            boolean unresolvedPeriod=("memory_search".equals(tool) || "memory_get".equals(tool)) && "targetPeriod".equals(name);
            if (!personalDefault && !unresolvedPeriod) args.remove(name);
        }
        if (args.path("fields").isArray()) {
            var fields = json.createObjectNode();
            for (JsonNode pair : args.path("fields")) {
                if (!pair.path("name").isString() || !pair.path("text").isString() || fields.has(pair.path("name").asString())) return json.nullNode();
                fields.set(pair.path("name").asString(), pair.path("text"));
            }
            args.set("fields", fields);
        }
        return args;
    }

    // Preserve the actual proposal. Never infer a date or unwrap a second JSON payload for a write.
    static boolean invalidStatement(String tool, JsonNode raw) {
        return ("memory_save".equals(tool) || "memory_revise".equals(tool))
                && (raw == null || !raw.path("statement").isString() || raw.has("arguments"));
    }

    @Bean
    AgentTool.Provider memoryCapabilities(MemoryOperations memory, ChannelMapper channel, AudienceDraft drafts) {
        var bindings = new ArrayList<AgentTool>();
        for (var def : tools) {
            String name = def.name();
            Policy policy = READS.contains(name) ? Policy.READ : switch (name) {
                case "memory_import", "memory_import_stop" -> Policy.ALONE;
                default -> Policy.WRITE;
            };
            AgentTool.Group group = "memory_forget".equals(name)
                    ? (turn, step, calls, budget) -> memory.executeForgetBatch(turn, step, calls, budget::stopped)
                    : null;
            bindings.add(new AgentTool(def, policy, call -> {
                try {
                    return memory.executeMemory(call.turn(), call.step(), call.id(), call.arguments(), call.budget()::stopped);
                } catch (org.springframework.dao.DataAccessException failure) {
                    if (!policy.read()) throw failure;
                    return memory.failedMemoryRead(call.turn(), call.id());
                }
            }, group));
        }
        for (Definition def : drafts.definitions()) {
            bindings.add(new AgentTool(def, Policy.WRITE, c -> {
                var progress = memory.beginDraft(c.turn(), c.step(), c.id(), c.budget().stopped());
                if (!"DISPATCHED".equals(progress.state())) return progress;
                var value = drafts.execute(def.name(), c.turn(), c.step(), c.arguments(),
                        c.budget().remaining(), c.budget()::account);
                return memory.finishDraft(c.turn(), c.step(), c.id(), value);
            }));
        }
        bindings.add(AgentTool.local(verbatim, Policy.DIRECT, memory::deliverPassage));
        var personal = List.copyOf(bindings);
        var shared = personal.stream().filter(tool -> Set.of("memory_search", "memory_get").contains(tool.definition().name())).toList();
        return scope -> switch (scope.entry()) {
            case "CHAT", "MAIN" -> personal;
            case "WORKER" -> shared;
            case "EXTERNAL" -> channel.groupMemoryFeed(scope.turn().turnId()).isPresent() ? shared : List.of();
            default -> List.of();
        };
    }
}
