package com.linkmind.conversation.work;

import com.linkmind.conversation.session.Session;
import com.linkmind.model.ModelClient.Definition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** The model evaluates meaning. The server validates verifiable evidence and notification transitions. */
record WorkCheck(String condition, String coverage, String note, String basis, String text, boolean finish,
                 Long revision, UUID instance) {
    private static final String DRAFT_PREFIX="这项委托尚未收齐可核实的回复。以下为私人提醒或草稿。\n\n";

    static Definition definition(ObjectMapper json) {
        return new Definition(WorkTools.CHECK,"""
                Record this observation. Compare the assigned condition with previousCheck. MATCH confirms it now, CLEAR resets it.
                UNKNOWN for insufficient evidence. Include every supporting verified eventId and senderId pair from the current
                revision, including still-relevant prior confirmations. With confirmations, copy revision and instance from
                the current grant. To MATCH, include one fresh verified agreement per required thread and sender. Otherwise
                return null for revision and instance. MISSING is only for a requested private reminder or draft at a
                scheduled deadline with uncollected replies. Never assert a person did not respond. Never finish on MISSING.
                Never infer a reply from delivery. note is private
                comparison state. text is the requested finding on MATCH, null to stay silent. finish only when the owner’s
                stopping condition is met. Partial or failed coverage cannot confirm a negative.
                """,json.readTree("""
                {"type":"object","additionalProperties":false,"required":["condition","coverage","note","basis","text","finish","revision","instance"],
                 "properties":{
                   "condition":{"type":"string","enum":["MATCH","CLEAR","UNKNOWN","MISSING"]},
                   "coverage":{"type":"string","enum":["COMPLETE","PARTIAL","FAILED","NO_ACCESS"]},
                   "revision":{"type":["integer","null"]},"instance":{"type":["string","null"]},
                   "note":{"type":"string","maxLength":1500},
                   "basis":{"type":"array","maxItems":40,"items":{"type":"object","additionalProperties":false,
                     "required":["eventId","senderId"],"properties":{"eventId":{"type":"string"},"senderId":{"type":"string"}}}},
                   "text":{"type":["string","null"]},"finish":{"type":"boolean"}}}
                """),2);
    }

    static boolean valid(JsonNode args) {
        if (!args.isObject() || !Set.of("condition","coverage","note","basis","text","finish","revision","instance")
                .containsAll(args.propertyNames()) || !args.path("note").isString()
                || !Session.validText(args.path("note").asString(),1500)
                || !args.path("finish").isBoolean() || !args.path("basis").isArray() || args.path("basis").size()>40) return false;
        if (args.hasNonNull("revision") != args.hasNonNull("instance")) return false;
        if (args.hasNonNull("instance")) {
            var revision=args.path("revision");
            if (!revision.isIntegralNumber() || !revision.canConvertToLong() || revision.asLong()<1
                    || !args.path("instance").isString()) return false;
            var id=args.path("instance").asString();
            try {
                if (!UUID.fromString(id).toString().equals(id)) return false;
            } catch (IllegalArgumentException invalid) { return false; }
        }
        String condition=args.path("condition").asString("");
        String coverage=args.path("coverage").asString("");
        if (!Set.of("MATCH","CLEAR","UNKNOWN","MISSING").contains(condition)
                || !Set.of("COMPLETE","PARTIAL","FAILED","NO_ACCESS").contains(coverage)
                || !"COMPLETE".equals(coverage) && !"UNKNOWN".equals(condition)
                || "UNKNOWN".equals(condition) && args.path("finish").asBoolean()
                || "MISSING".equals(condition) && (!args.hasNonNull("instance") || !args.hasNonNull("text")
                        || args.path("finish").asBoolean() || args.path("text").asString("").length()+DRAFT_PREFIX.length()>6000)
                || !args.path("text").isNull() && (!"MATCH".equals(condition) && !"MISSING".equals(condition)
                     || !args.path("text").isString() || !Session.validText(args.path("text").asString(),6000))) return false;
        var unique=new HashSet<UUID>();
        for (var fact : args.path("basis")) {
            if (!fact.isObject() || fact.size()!=2 || !fact.path("eventId").isString() || !fact.path("senderId").isString()
                    || !Session.validText(fact.path("senderId").asString(),512)) return false;
            String id=fact.path("eventId").asString();
            try {
                var event=UUID.fromString(id);
                if (!event.toString().equals(id) || !unique.add(event)) return false;
            } catch (IllegalArgumentException invalid) { return false; }
        }
        return true;
    }

    static WorkCheck parse(JsonNode args) {
        return new WorkCheck(args.path("condition").asString(),args.path("coverage").asString(),
                args.path("note").asString(),args.path("basis").toString(),args.path("text").asString(null),
                args.path("finish").asBoolean(),args.hasNonNull("revision") ? args.path("revision").asLong() : null,
                args.hasNonNull("instance") ? UUID.fromString(args.path("instance").asString()) : null);
    }

    String finding() {
        return "MISSING".equals(condition) ? DRAFT_PREFIX + text : text;
    }

    String reason() {
        return switch (coverage) {
            case "NO_ACCESS" -> "WORK_NO_ACCESS";
            case "PARTIAL" -> "WORK_PARTIAL";
            case "FAILED" -> "WORK_CHECK_FAILED";
            default -> "WORK_QUIET";
        };
    }
}
