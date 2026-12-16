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
                "Reply with one exact passage alone. For a memory value supply itemId, revision, sourceId and asOf. "
                + "For a user passage leave those first two and asOf null. Exclude framing delimiters.",
                json.readTree("""
                    {"type":"object","properties":{
                      "asOf":{"type":["string","null"],"description":"Applicable local date (YYYY-MM-DD)."},
                      "itemId":{"type":["string","null"]},"revision":{"type":["integer","null"]},
                      "sourceId":{"type":["string","null"],"description":"Revision source or user message ID, null for sole input."},
                      "passage":{"type":["string","null"],"description":"Exact text from statement, field or message. Null for long user text selected by boundaries."},
                      "before":{"type":"string","description":"Unique literal prefix immediately before the user passage, otherwise empty."},
                      "after":{"type":"string","description":"Unique literal suffix immediately after the user passage, otherwise empty."}},
                     "required":["itemId","revision","asOf","sourceId","passage","before","after"],"additionalProperties":false}
                    """),1);

        tools = List.of(
            request("memory_search", "Recall facts, original messages and linked accounts by name or ID. Account IDs identify users internally. Public handles require separate evidence.",
                List.of("query"), "namedSubject", "scopeBasis", "asOf", "until"),
            request("memory_get", "Read a fact with itemId alone. For a passage use sourceId with its exact quote, or sourceId + sourceVersion + fragment. For an entityId use memory_list.",
                List.of(), "itemId", "sourceId", "quote", "sourceVersion", "fragment", "offset", "asOf", "until"),
            tool("memory_list", "Open profiles[].id or entities[].id as entityId, or a topicId. Continue with nextAfterItemId.", "afterItemId","topicId","entityId"),
            tool("memory_import", "Import a user-supplied document or batch on request. Call alone for a direct receipt, without separate saves.", "sourceId"),
            tool("memory_import_status", "Check import progress and committed results. Null lists recent imports.", "importId"),
            tool("memory_import_stop", "Stop an import on request, keeping committed results. Call alone. Null selects the sole active import.", "importId"),
            request("memory_save", "Save a new fact from the current user turn only. Never use this to combine earlier records. Only report saved after a successful receipt.",
                List.of("statement","quote"), "sourceId", "subject", "subjectMention", "validFrom", "validUntil", "fields"),
            request("memory_revise", "Replace an existing fact from validFrom with an exact quote from this user turn. A temporary change reverts at validUntil.",
                List.of("itemId","expectedRevision","statement","quote"),"sourceId","subject","subjectMention","validFrom","validUntil","fields"),
            tool("memory_support", "Add an exact corroborating quote without changing the fact.", "itemId", "expectedRevision", "sourceId", "quote"),
            tool("memory_forget", "Forget all versions by itemId or one source passage by sourceId and exact quote.", "itemId","sourceId","quote"),
            tool("memory_grant", "Authorize one field for a verified reader. Continuous grants include future revisions.",
                "itemId","expectedRevision","audienceId","field","continuous","sourceId","quote","purpose","expiresAt"),
            tool("memory_revoke", "Revoke a grant by ID with the user's supporting quote.", "grantId","sourceId","quote"),
            tool("memory_list_grants", "List current grants, optionally filtered by item or audience. Continue with nextAfterGrantId.",
                "itemId","audienceId","afterGrantId"),
            tool("memory_revoke_source", "Withdraw an entire source, including evidence and grants.", "sourceId"));
    }

    public boolean handles(String name) {
        return tools.stream().anyMatch(tool -> tool.name().equals(name));
    }

    private Definition tool(String name, String description, String... keys) {
        return AgentTool.define(name, description, this::property, keys);
    }

    // Provider strict mode requires even optional fields to be filled with nulls.
    private Definition request(String name, String description, List<String> required, String... optional) {
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        for (String key : required) properties.putObject(key).put("type", key.equals("expectedRevision") ? "integer" : "string");
        for (String key : optional) properties.set(key, property(key));
        schema.set("required", json.valueToTree(required));
        return new Definition(name, description, schema, 1, false);
    }

    private JsonNode property(String key) {
        return switch (key) {
            case "asOf" -> optional("ISO date for fact validity and message occurrence. Omit for current facts and all history.");
            case "until" -> optional("Exclusive end of an asOf range. Defaults to the next day.");
            case "validFrom", "validUntil" -> optional("ISO date or offset timestamp. Unspecified start defaults to today.");
            case "subject" -> optional("Who the statement concerns. Null for general or unclear.", "owner", "other");
            case "scopeBasis" -> optional("For a shared matter, quote the relevant words of the current request.");
            case "namedSubject" -> optional("For another person or group, quote their name from the current request.");
            case "subjectMention" -> optional("Exact reference to the subject in the quote.");
            case "fields" -> json.readTree("""
                    {"type":["array","null"],"items":{"type":"object","properties":{"name":{"type":"string"},"text":{"type":"string"}},"additionalProperties":false,"required":["name","text"]},"description":"Separately shareable excerpts copied exactly from the quote."}
                    """);
            case "purpose" -> optional("Null follows the registered purpose.",
                    "draft", "group_reply", "work");
            case "expiresAt" -> optional("Exclusive ISO authorization expiry.");
            case "sourceId" -> optional("Source ID. Null selects the sole user input.");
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
        boolean search = "memory_search".equals(tool);
        boolean lookup = search || "memory_get".equals(tool);
        for (String key : List.copyOf(args.propertyNames()))
            if (args.path(key).isNull() && !(lookup && key.equals("targetPeriod"))) args.remove(key);
        if (search) args.put("subject", args.has("scopeBasis") ? "everyone" : "owner");
        if (lookup && (args.has("asOf") || args.has("until"))) {
            if (!args.has("asOf") || args.has("targetPeriod")) return json.nullNode();
            var period = args.putObject("targetPeriod");
            period.set("from", args.remove("asOf"));
            if (args.has("until")) period.set("until", args.remove("until"));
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
        AgentTool.Handler execute = call -> memory.executeMemory(call.turn(), call.step(), call.id(), call.arguments(), call.budget()::stopped);
        AgentTool.Handler read = call -> {
            try {
                return execute.execute(call);
            } catch (org.springframework.dao.DataAccessException failure) {
                return memory.failedMemoryRead(call.turn(), call.id());
            }
        };
        for (var def : tools) {
            String name = def.name();
            Policy policy = READS.contains(name) ? Policy.READ : switch (name) {
                case "memory_import", "memory_import_stop" -> Policy.ALONE;
                default -> Policy.WRITE;
            };
            AgentTool.Group group = "memory_forget".equals(name)
                    ? (calls, workers) -> {
                        var first = calls.getFirst();
                        return memory.executeForgetBatch(first.turn(), first.step(), calls, first.budget()::stopped);
                    }
                    : null;
            bindings.add(new AgentTool(def, policy, policy.read() ? read : execute, group));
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
        var shared = List.of(
                new AgentTool(request("memory_search", "Find facts shared with this audience.", List.of("query"),"asOf","until"),
                        Policy.READ, read),
                new AgentTool(request("memory_get", "Read a shared item.", List.of("itemId"),"asOf","until"),
                        Policy.READ, read));
        return scope -> switch (scope.entry()) {
            case "CHAT", "MAIN" -> personal;
            case "WORKER" -> shared;
            case "EXTERNAL" -> channel.groupMemoryFeed(scope.turn().turnId()).isPresent() ? shared : List.of();
            default -> List.of();
        };
    }
}
