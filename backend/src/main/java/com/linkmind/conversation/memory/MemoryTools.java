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
                "Deliver one unchanged value or passage as the entire reply. For a directly usable value from a published revision in this turn, supply the task date as asOf, copy its itemId, revision, sourceId and exact value into passage, and leave before and after empty. Use today for a current value. For a current user message, leave itemId, revision and asOf null. Use when the user's requested output "
                + "is an exact copy, including when proofreading finds nothing to correct. Identify which characters introduce or surround the requested text and which belong to the text itself. "
                + "Call alone without accompanying commentary. If edits are needed, write the edited result normally.",
                json.readTree("""
                    {"type":"object","properties":{
                      "asOf":{"type":["string","null"],"description":"ISO local date the delivered value must apply to. Null for a user-message passage."},"itemId":{"type":["string","null"]},"revision":{"type":["integer","null"]},"sourceId":{"type":["string","null"],"description":"Source UUID from the selected revision, or the current user message UUID (null for the sole input)."},
                      "passage":{"type":["string","null"],"description":"For a retrieved revision, copy the required value exactly from its statement or fields. For a user message, copy the requested text excluding presentation delimiters, or use null with boundaries for a long passage."},
                      "before":{"type":"string","description":"Unique literal text immediately BEFORE the requested passage, including an opening delimiter if it only presents the passage. Empty for a retrieved value or the start of a message."},
                      "after":{"type":"string","description":"Unique literal text immediately AFTER the passage, including a closing delimiter if it only presents the passage. Empty for a retrieved value or the end of a message."}},
                     "required":["itemId","revision","asOf","sourceId","passage","before","after"],"additionalProperties":false}
                    """),1);

        var list = new ArrayList<Definition>();
        list.add(tool("memory_search", "Look up a missing fact from prior interactions that would change the answer. "
                + "Search by task, topic or remembered detail. Matches include topic cues, eligible statements and passages. Query the missing fact using wording someone might have used to state it, including synonyms. When the task concerns which fact applies on a particular day, supply that day in targetPeriod on each lookup. Dates in query text do not select versions. "
                + "Group related revisions by topic when useful. Topics are navigation hints, not evidence. Results distinguish applicable memories and past statements. Preserve who each statement describes when applying it.",
                "query", "fallbackQuery", "subject", "namedSubject", "scopeBasis", "kind", "targetPeriod"));
        list.add(tool("memory_get", "Read an item by itemId, or read a history passage by sourceId and quote. "
                + "To resolve a reference in a passage, read the neighboring fragment of the same sourceId and sourceVersion by ordinal, with quote null. For more of a long passage use nextOffset.",
                "itemId", "sourceId", "quote", "sourceVersion", "fragment", "offset", "targetPeriod"));
        list.add(tool("memory_list", "List the owner's currently applicable saved memories when asked for an inventory. "
                + "Each page has up to 12 memories across topics. Pass null for the first page. "
                + "For a complete list, follow nextAfterItemId until absent. If you stop early, say that the list is partial and give the continuation cursor.",
                "afterItemId"));
        list.add(tool("memory_import", "Start an asynchronous import when the user expressly asks you to save a supplied document, notes, or several facts for future use. Select the current user message containing the complete material. Call this tool by itself, without writing an acknowledgement first. Its committed receipt is delivered directly. Do not call individual save tools for the same material.", "sourceId"));
        list.add(tool("memory_import_status", "Read the actual progress and committed results of a memory import. Use a known importId or null to inspect recent imports. Call alone to display progress directly, or use the receipt in your answer when the user asks about specific entries.", "importId"));
        list.add(tool("memory_import_stop", "Stop a memory import on the user's request. Use the known importId, or null if only one import is active. Previously committed results remain. Call this tool by itself, without an acknowledgement first.", "importId"));
        list.add(tool("memory_save", "Save one independent fact with its scope, uncertainty, and exact supporting quote from the current source.",
                "relationship", "statement", "sourceId", "quote", "subject", "subjectMention", "validFrom", "validUntil", "fields"));
        list.add(tool("memory_revise", "Apply a correction the user requests to an existing memory, using its current revision and the user’s supporting quotation. "
                + "For the same fact, state its replacement and effective start. Earlier values stay in history. Set validUntil only when the replacement itself ends and the preceding value should resume.", "itemId","expectedRevision","statement","sourceId","quote","subject","subjectMention","validFrom","validUntil","fields"));
        list.add(tool("memory_support", "Add independent evidence to the current revision when the user corroborates an existing fact. "
                + "Cite an exact quote from one current user passage.", "itemId", "expectedRevision", "sourceId", "quote"));
        list.add(tool("memory_forget", "Forget a whole item, including all revisions, using its itemId from a memory lookup or dateChoices. No date is needed. For a single history passage, use its sourceId and exact quote.",
                "itemId","sourceId","quote"));
        list.add(tool("memory_grant", "Authorize use of one shareable field for a verified audience under the user's instruction. Continuous grants cover later revisions of that field.",
                "itemId","expectedRevision","audienceId","field","continuous","sourceId","quote","purpose","expiresAt"));
        list.add(tool("memory_revoke", "Withdraw an existing usage grant at the user's request using the grantId from memory_list_grants or a grant receipt.", "grantId","sourceId","quote"));
        list.add(tool("memory_list_grants", "Find current permissions by listing the owner's grants. All filters may be null. Returns reader names, purposes and grant IDs for revocation. Use nextAfterGrantId to continue.",
                "itemId","audienceId","afterGrantId"));
        list.add(tool("memory_revoke_source", "Withdraw an entire previously identified source from future memory use, including its evidence and usage grants.",
                "sourceId"));
        this.tools = List.copyOf(list);
    }

    public boolean handles(String name) {
        return tools.stream().anyMatch(tool -> tool.name().equals(name));
    }

    List<Definition> forEntry(String entry) {
        if ("CHAT".equals(entry) || "MAIN".equals(entry)) return tools;
        if ("WORKER".equals(entry)) return sharedReadTools();
        return List.of();
    }

    List<Definition> sharedReadTools() {
        return tools.stream().filter(tool -> Set.of("memory_get", "memory_search").contains(tool.name())).toList();
    }

    private Definition tool(String name, String description, String... keys) {
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (String key : keys) {
            if ("memory_search".equals(name) && "subject".equals(key)) {
                properties.set(key, json.readTree("""
                        {"type":["string","null"],"enum":["owner","other","everyone",null],"description":"Whose evidence is relevant? Owner or null for the user's own situation, preferences or tools, even within a named project. Other for someone else. Everyone for shared records, decisions or outcomes."}
                        """));
            } else {
                properties.set(key, property(key));
            }
            required.add(key);
        }
        return new Definition(name, description, schema, 1);
    }

    private JsonNode property(String key) {
        if (key.equals("relationship")) return json.readTree("""
                {"type":"string","enum":["independent","replacement","corroboration"],"description":"How does the user's statement relate to an earlier fact? Independent records a separate fact. Replacement changes an existing fact. Corroboration supplies a new source for the same fact. The latter two attach to the existing item and revision."}
                """);
        if (key.equals("subject")) return json.readTree("""
                {"type":["string","null"],"enum":["owner","other",null],"description":"Whose situation the fact describes or the query needs to resolve. Use owner for the user's own preferences, belongings or arrangements, other for a different person's or group's, and null for general or ambiguous matters. The speaker may be describing somebody else."}
                """);
        if (key.equals("scopeBasis")) return json.readTree("""
                {"type":["string","null"],"description":"If broadening a personal search to other people, copy the words from the current request that identify the shared matter, comparison, or other people whose details the user needs. A miss on a personal question alone does not broaden its scope. Otherwise null."}
                """);
        if (key.equals("namedSubject")) return json.readTree("""
                {"type":["string","null"],"description":"Copy an explicitly named person or group when the current question is about them. Use null for the user's own situation. Put project names, objects, places and other topics in query, not here."}
                """);
        if (key.equals("subjectMention")) return json.readTree("""
                {"type":["string","null"],"description":"Copy the exact words in the evidence quote referring to the subject (a name, relationship or pronoun). Null if the quote does not identify the subject."}
                """);
        if (key.equals("fallbackQuery")) return json.readTree("""
                {"type":["string","null"],"description":"An alternative search string for the same missing fact, in likely source wording. Use distinct synonyms and terms for what needs to be resolved. Used only if the first wording does not find supporting facts. Null when an alternative adds nothing."}
                """);
        if (key.equals("afterItemId")) return json.readTree("""
                {"type":["string","null"],"description":"The nextAfterItemId returned by the previous memory_list call, or null to start."}
                """);
        if (key.equals("targetPeriod")) return json.readTree("""
                {"type":["object","null"],"properties":{"from":{"type":["string","null"]},"until":{"type":["string","null"]}},
                 "additionalProperties":false,"required":["from","until"],"description":"Requested applicability interval in ISO local dates, with exclusive until. For a specific day use that date through the following date. For the present moment use an object with both bounds null. A null object leaves time unspecified and may return a choice of revision periods. For history this filters when a message occurred."}
                """);
        if (key.equals("fields")) return json.readTree("""
                {"type":["array","null"],"items":{"type":"object","properties":{"name":{"type":"string"},"text":{"type":"string"}},
                 "additionalProperties":false,"required":["name","text"]},"description":"Optional independently shareable fields. Each text must be copied verbatim from the evidence quote."}
                """);
        if (key.equals("purpose")) return json.readTree("""
                {"type":["string","null"],"enum":["draft","group_reply","work",null],"description":"Authorized use of this resource. Null follows its registered purpose."}
                """);
        if (key.equals("expiresAt")) return json.readTree("""
                {"type":["string","null"],"description":"Exclusive authorization end in ISO date or timestamp form when the owner sets a limit."}
                """);
        if (key.equals("kind")) return json.readTree("""
                {"type":"string","enum":["all","revisions","history"]}
                """);
        String type = switch (key) {
            case "expectedRevision", "fragment", "offset" -> "integer";
            case "continuous", "includePending" -> "boolean";
            default -> "string";
        };
        var node = json.createObjectNode();
        node.putArray("type").add(type).add("null");
        if (key.equals("sourceId")) node.put("description", "Current user message UUID; null selects the sole current input for evidence. For history expansion or forgetting use its returned source.");
        return node;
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

    @Bean
    AgentTool.Provider memoryCapabilities(MemoryOperations memory, ChannelMapper channel, AudienceDraft drafts) {
        return scope -> {
            var result = new ArrayList<AgentTool>();
            var visible = "EXTERNAL".equals(scope.entry()) && channel.groupMemoryFeed(scope.turn().turnId()).isPresent()
                    ? sharedReadTools() : forEntry(scope.entry());
            for (var def : visible) {
                String name = def.name();
                Policy policy = READS.contains(name) ? Policy.READ : switch (name) {
                    case "memory_import", "memory_import_stop" -> Policy.ALONE;
                    default -> Policy.WRITE;
                };
                AgentTool.Group group = "memory_forget".equals(name)
                        ? (turn, step, calls, budget) -> memory.executeForgetBatch(turn, step, calls.stream()
                            .map(c -> new MemoryOperations.ForgetCall(c.id(), c.arguments())).toList(), budget::stopped)
                        : null;
                result.add(new AgentTool(def, policy, call -> {
                    try {
                        return memory.executeMemory(call.turn(), call.step(), call.id(), call.arguments(), call.budget()::stopped);
                    } catch (org.springframework.dao.DataAccessException failure) {
                        if (!policy.read()) throw failure;
                        return memory.failedMemoryRead(call.turn(), call.id());
                    }
                }, group));
            }
            if (scope.personal()) {
                for (Definition def : drafts.definitions()) {
                    result.add(new AgentTool(def, Policy.WRITE, c -> {
                        var progress = memory.beginDraft(c.turn(), c.step(), c.id(), c.budget().stopped());
                        if (!"DISPATCHED".equals(progress.state())) return progress;
                        var value = drafts.execute(def.name(), c.turn(), c.step(), c.arguments(),
                                c.budget().remaining(), c.budget()::account);
                        return memory.finishDraft(c.turn(), c.step(), c.id(), value);
                    }));
                }
                result.add(AgentTool.local(verbatim, Policy.DIRECT, memory::deliverPassage));
            }
            return result;
        };
    }
}
