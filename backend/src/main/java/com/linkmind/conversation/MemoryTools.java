package com.linkmind.conversation;

import com.linkmind.model.ModelClient.Definition;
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
    private final List<Definition> tools;
    private final ObjectMapper json;
    public static final Set<String> READS = Set.of("memory_search", "memory_get", "memory_list_grants", "memory_import_status");

    public MemoryTools(ObjectMapper json) {
        this.json = json;
        var list = new ArrayList<Definition>();
        list.add(tool("memory_search", "Look up a missing fact from prior interactions that would change the answer. "
                + "Matching uses words in eligible statements and passages. Query the missing fact using wording someone might have used to state it, including synonyms. When the task concerns which fact applies on a particular day, supply that day in targetPeriod on each lookup. Dates in query text do not select versions. "
                + "Results distinguish applicable memories, past statements and unresolved candidates. Preserve who each statement describes when applying it.",
                "query", "fallbackQuery", "subject", "namedSubject", "scopeBasis", "kind", "targetPeriod","includePending"));
        list.add(tool("memory_get", "Read an item by itemId, or read a history passage by sourceId and quote. "
                + "To resolve a reference in a passage, read the neighboring fragment of the same sourceId and sourceVersion by ordinal, with quote null. For more of a long passage use nextOffset.",
                "itemId", "sourceId", "quote", "sourceVersion", "fragment", "offset", "targetPeriod","includePending"));
        list.add(tool("memory_import", "Start an asynchronous import when the user expressly asks you to save a supplied document, notes, or several facts for future use. Select the current user message containing the complete material. Call this tool by itself, without writing an acknowledgement first. Its committed receipt is delivered directly. Do not call individual save tools for the same material.", "sourceId"));
        list.add(tool("memory_import_status", "Read the actual progress and committed results of a memory import. Use a known importId or null to inspect recent imports. Call alone to display progress directly, or use the receipt in your answer when the user asks about specific entries.", "importId"));
        list.add(tool("memory_import_stop", "Stop a memory import on the user's request. Use the known importId, or null if only one import is active. Previously committed results remain. Call this tool by itself, without an acknowledgement first.", "importId"));
        list.add(tool("memory_save", "Save one fact the user explicitly asked to remember, or a candidate they expressly asked to keep for review. Ordinary statements are learned asynchronously; do not call this tool for them. Classify its relationship to what the user previously established. A new item represents an independent fact. Cite the supporting current user message and an exact quote from the original authorized source. "
                + "Explicit user requests can be saved now. Ordinary observations may be learned in the background.",
                "relationship", "statement", "sourceId", "quote", "subject", "subjectMention", "validFrom", "validUntil", "candidate", "fields"));
        list.add(tool("memory_revise", "Correct an existing memory using the displayed revision and a continuous quote from the current user that supports the subject and replacement, even if it spans sentences. "
                + "For a change to the same fact, supply the replacement value and its effective start on the same item. Earlier values remain available for their earlier dates automatically. Set validUntil only when the replacement itself ends and the preceding value should resume.", "itemId","expectedRevision","statement","sourceId","quote","subject","subjectMention","validFrom","validUntil","candidate","fields"));
        list.add(tool("memory_support", "Add independent evidence to the current revision when the user corroborates an existing fact. "
                + "Cite an exact quote from one current user passage.", "itemId", "expectedRevision", "sourceId", "quote"));
        list.add(tool("memory_confirm", "Publish the candidate the user has resolved. Supply the candidate revision and the current revision shown to the user.",
                "itemId","candidateRevision","expectedRevision","sourceId","quote"));
        list.add(tool("memory_forget", "Stop using the specified fact across conversations. Target an item or the exact source and quote returned by history search.",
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
        if ("WORKER".equals(entry)) return tools.stream().filter(tool -> Set.of("memory_get","memory_search").contains(tool.name())).toList();
        return List.of();
    }

    private Definition tool(String name, String description, String... keys) {
        var schema = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        var properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (String key : keys) {
            if ("memory_search".equals(name) && "subject".equals(key)) {
                properties.set(key, json.readTree("""
                        {"type":["string","null"],"enum":["owner","other","everyone",null],"description":"Whose evidence is relevant? Owner or null retrieves the user's own situation plus unattributed facts. Other selects others' arrangements. Use everyone for shared project records, decisions or outcomes: observations and follow-up actions can come from different contributors. The fact the user asks about a project does not make the user its sole witness."}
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
        if (key.equals("includePending")) return json.readTree("{\"type\":[\"boolean\",\"null\"],\"description\":\"Include unconfirmed suggestions when the owner asks to inspect or confirm them, or a specific unresolved detail would change the current result. Use them only as leads for clarification.\"}");
        if (key.equals("scopeBasis")) return json.readTree("""
                {"type":["string","null"],"description":"If broadening a personal search to other people, copy the words from the current request that identify the shared matter, comparison, or other people whose details the user needs. A miss on a personal question alone does not broaden its scope. Otherwise null."}
                """);
        if (key.equals("namedSubject")) return json.readTree("""
                {"type":["string","null"],"description":"When the CURRENT user request explicitly asks about a named person or group, copy that person's or group's name exactly from the current request. This selects the named subject instead of the broad subject category. Use null for the user's own unnamed arrangements and general questions."}
                """);
        if (key.equals("subjectMention")) return json.readTree("""
                {"type":["string","null"],"description":"Copy the exact words in the evidence quote referring to the subject (a name, relationship or pronoun). Null if the quote does not identify the subject."}
                """);
        if (key.equals("fallbackQuery")) return json.readTree("""
                {"type":["string","null"],"description":"An alternative search string for the same missing fact, in likely source wording. Use distinct synonyms and terms for what needs to be resolved. Used only if the first wording does not find supporting facts. Null when an alternative adds nothing."}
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
            case "expectedRevision", "candidateRevision", "fragment", "offset" -> "integer";
            case "continuous", "candidate", "includePending" -> "boolean";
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
}
