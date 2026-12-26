package com.linkmind.conversation.work;

import com.linkmind.channel.ChannelTools;
import com.linkmind.channel.archive.ArchiveTools;
import com.linkmind.channel.archive.HistoryWork;
import com.linkmind.agent.tool.AgentTool.Policy;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.session.Session;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
public class WorkTools {
    static final String RECURRING = "accept_recurring_work";
    static final String CHANGE_SCHEDULE = "manage_schedule";
    static final String ACCEPT = "accept_work";
    static final String MANAGE = "manage_work";
    public static final String READ = "read_work";
    static final String HISTORY = "accept_history_work";
    static final String CHECKPOINT = "save_reading";
    static final String CHECK = "complete_work_check";
    static final String SCHEDULE = "schedule_work";
    static final String WAIT = "wait_for_work_input";
    static final String REPORT = "report_work";
    static final String UPDATE = "report_work_update";
    static final String HAND_BACK = "hand_back_work_input";
    private final List<Definition> main;
    private final List<Definition> worker;
    private final Set<String> names;

    WorkTools(ObjectMapper json) {
        main = List.of(
            tool(json, ACCEPT, "Accept an explicit assignment across turns. Include limits, dependencies and decisions. "
                    + "Set observation only for an authorized read-only follow-up, otherwise null.",
                    "title", "goal", "observation"),
            tool(json, RECURRING, """
                    Schedule a one-off, repeating or event-triggered assignment only on a direct owner request.
                    Any trigger wakes the same work. Use [] only with event threads. ISO offsets and IANA zone.
                    Use fixedText for a constant reminder with no model; dynamic checks (>=60s) use null.
                    Include conditions, limits, evidence and stopping criteria in goal. Use scope only for explicit grants.
                    Register required agreements in scope.confirmations using every required thread and exact sender ID.
                    Ask for missing stable identities before accepting. Reports return to the origin (public in a group).
                    Confirm actual timing, coverage and audience.
                    """, "title", "goal", "zone", "triggers", "fixedText", "scope"),
            tool(json, CHANGE_SCHEDULE, """
                    Use the current workId and version. PAUSE, RESUME, CANCEL affect the entire assignment.
                    PAUSE_TRIGGER and RESUME_TRIGGER control time triggers. RUN once now. STOP only this run.
                    For all those actions, always use "zone":null,"triggers":null,"targetAt":null,"moveTo":null.
                    EDIT replaces zone and triggers. MOVE sets moveTo. MOVE or SKIP may select a targetAt (default next).
                    Unused values must be JSON null. Strings "null", "" and placeholder dates are invalid.
                    """, "workId", "version", "action", "zone", "triggers", "targetAt", "moveTo"),
            tool(json, HISTORY, "Delegate a long review of one authorized thread. Use target UUID from find_conversations as thread. ISO offsets, from inclusive, "
                    + "until exclusive. Include exact delivery audience and limits. No subscription.",
                    "title", "goal", "thread", "from", "until"),
            tool(json, MANAGE, """
                    Control one assignment at its current version. reply answers or steers. queue waits. interrupt_and_send
                    replaces the run. withdraw ends the assignment. Only pause and resume allow empty text.
                    revise replaces an idle scheduled assignment's full goal or exact fixed reminder text. It resets old
                    confirmations but keeps calendar, source and recipient limits. Use manage_schedule for timing alone.
                    """,
                    "workId", "version", "action", "text"),
            tool(json, READ, "Read current questions, results, schedule and receipts for one assignment.", "workId"));
        worker = List.of(
            tool(json, CHECKPOINT, "Save a cumulative private note (≤6000 characters) with IDs, dates, corrections and gaps. Automatically "
                    + "advances this review.", "note"),
            tool(json, SCHEDULE, "Wait once until a future ISO time with UTC offset. Give the reason to resume.", "at", "reason"),
            WorkCheck.definition(json),
            ChannelTools.QUESTION,
            tool(json, WAIT, "Use JSON null for eventKey on scheduled work. Every existing source remains subscribed. "
                    + "Other assignments may wait for a request ID. Set question only when awaiting an owner decision.", "question", "eventKey"),
            tool(json, REPORT, "Send this run's requested reminder or result to the owner. Closes non-recurring work.", "text"),
            tool(json, UPDATE, "Report a material change and its evidence to the owner. Keeps work open.", "text"),
            tool(json, HAND_BACK, "Return the latest out-of-scope human input to the main assistant with a brief reason.", "text"));
        names = java.util.stream.Stream.concat(main.stream(), worker.stream()).map(Definition::name)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    List<Definition> forEntry(String entry) {
        return switch (entry) {
            case "MAIN" -> main;
            case "CHAT" -> main.stream().filter(d -> !HISTORY.equals(d.name())).toList();
            case "WORKER" -> worker;
            default -> List.of();
        };
    }

    public boolean contains(String name) {
        return names.contains(name);
    }

    Optional<Definition> find(String entry, String name) {
        return forEntry(entry).stream().filter(tool -> tool.name().equals(name)).findFirst();
    }

    public boolean readOnly(String name) {
        return READ.equals(name);
    }

    static boolean scheduleTool(String name) {
        return RECURRING.equals(name) || CHANGE_SCHEDULE.equals(name);
    }

    public boolean valid(String name, JsonNode args) {
        if (!args.isObject()) return false;
        return switch (name) {
            case HISTORY -> args.size()==5 && validText(args,"title",90) && validText(args,"goal",6000)
                    && validText(args,"thread",1024) && validText(args,"from",64) && validText(args,"until",64);
            case CHECK -> WorkCheck.valid(args);
            case CHECKPOINT -> args.size()==1 && validText(args,"note",6000);
            case RECURRING -> Set.of("title","goal","zone","triggers","fixedText","scope","days","time")
                    .containsAll(args.propertyNames()) && (!args.has("fixedText") || nullableText(args,"fixedText",2000))
                    && validText(args,"title",90) && validText(args,"goal",6000)
                    && WorkTriggers.valid(args.path("scope"))
                    && (!args.hasNonNull("triggers") || !args.path("triggers").isEmpty()
                        || !args.path("scope").path("threads").isEmpty())
                    && (!args.hasNonNull("fixedText") || !args.hasNonNull("scope") || WorkTriggers.fixed(args.path("scope")))
                    && WorkSchedule.from(args).isPresent();
            case CHANGE_SCHEDULE -> Set.of("workId","version","action","days","time","zone","triggers","targetAt","moveTo")
                    .containsAll(args.propertyNames()) && versioned(args) && WorkSchedule.validChange(args);
            case ACCEPT -> (args.size()==2 || args.size()==3 && args.has("observation")
                    && (args.path("observation").isNull() || ObservationSpec.valid(args.path("observation"))))
                    && validText(args, "title", 90) && validText(args, "goal", 6000);
            case READ -> args.size() == 1 && id(args) != null;
            case MANAGE -> args.size() == 4 && versioned(args) && validManagement(args);
            case SCHEDULE -> args.size()==2 && validText(args,"at",64) && validText(args,"reason",1000);
            case ChannelTools.ASK_OWNER -> args.size()==1 && validText(args,"question",2000);
            case WAIT -> args.size() == 2 && nullableText(args, "question", 2000) && nullableText(args, "eventKey", 120);
            case REPORT, UPDATE, HAND_BACK -> args.size() == 1 && validText(args, "text", 6000);
            default -> false;
        };
    }

    private static boolean versioned(JsonNode args) {
        var version = args.path("version");
        return id(args) != null && version.isIntegralNumber() && version.canConvertToLong() && version.asLong() > 0;
    }

    private static boolean validManagement(JsonNode args) {
        String action = args.path("action").asString("");
        return switch (action) {
            case "pause", "resume" -> args.path("text").isString()
                    && (args.path("text").asString().isBlank() || validText(args, "text", 6000));
            case "reply", "queue", "interrupt_and_send", "withdraw", "revise" -> validText(args, "text", 6000);
            default -> false;
        };
    }

    static UUID id(JsonNode args) {
        String id = args.path("workId").asString("");
        if (id.length() != 36) return null;
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static boolean nullableText(JsonNode args, String name, int limit) {
        return args.path(name).isNull() || validText(args, name, limit);
    }

    private static boolean validText(JsonNode args, String name, int limit) {
        return args.path(name).isString() && Session.validText(args.path(name).asString(), limit);
    }

    private static Definition tool(ObjectMapper json, String name, String description, String... keys) {
        var definition = AgentTool.define(name, description, key -> {
            if ("observation".equals(key)) return ObservationSpec.schema(json);
            if ("scope".equals(key)) return WorkTriggers.schema(json);
            if ("triggers".equals(key)) return WorkSchedule.triggerSchema(json).put("description",CHANGE_SCHEDULE.equals(name)
                    ? "EDIT only. For every other action use JSON null, never [] or a string."
                    : "One or more time triggers, or [] for event-only work.");
            var field = json.createObjectNode();
            boolean edit = CHANGE_SCHEDULE.equals(name);
            String type = switch (key) {
                case "version" -> "integer";
                case "days" -> "array";
                default -> "string";
            };
            if ("fixedText".equals(key) || WAIT.equals(name) || edit && Set.of("zone","targetAt","moveTo").contains(key))
                field.putArray("type").add(type).add("null");
            else field.put("type", type);
            if (edit && "zone".equals(key)) field.put("description","IANA zone only for EDIT. Otherwise use JSON null.");
            if (edit && "targetAt".equals(key)) field.put("description","Original ISO date-time with offset for a selected MOVE or SKIP. Otherwise use JSON null.");
            if (edit && "moveTo".equals(key)) field.put("description","Destination ISO date-time with offset for MOVE only. Otherwise use JSON null.");
            if ("days".equals(key)) field.putObject("items").put("type", "integer").put("minimum", 1).put("maximum", 7);
            if ("action".equals(key)) field.set("enum", json.valueToTree(edit
                    ? List.of(WorkSchedule.Action.values())
                    : List.of("reply", "queue", "pause", "resume", "interrupt_and_send", "withdraw", "revise")));
            return field;
        }, keys);
        if (RECURRING.equals(name)) return new Definition(name,description,definition.parameters(),3);
        return WAIT.equals(name) || ACCEPT.equals(name) || MANAGE.equals(name) || scheduleTool(name) ? new Definition(name,description,definition.parameters(),2) : definition;
    }

    @Bean
    AgentTool.Provider workCapabilities(WorkService service, ArchiveTools archives,
                                       HistoryWork history) {
        return scope -> {
            if (!scope.allowed() || (!scope.personal() && !"WORKER".equals(scope.entry()))
                    || "CHAT".equals(scope.entry()) && !scope.webOwner() || !service.available(scope)) return List.of();
            boolean schedules=!scope.ownerIngress() || service.scheduleAllowed(scope.turn(),null);
            var grant="WORKER".equals(scope.entry()) ? service.triggerPolicy(scope) : Optional.<WorkTriggerMapper.Scope>empty();
            return forEntry(scope.entry()).stream()
                .filter(def -> schedules || !scheduleTool(def.name()))
                .filter(def -> !CHECK.equals(def.name()) || grant.isPresent())
                .filter(def -> !SCHEDULE.equals(def.name()) || grant.map(WorkTriggerMapper.Scope::followUp).orElse(true))
                .filter(def -> !Set.of(REPORT,UPDATE).contains(def.name()) || !grant.map(WorkTriggerMapper.Scope::checkRequired).orElse(false))
                .filter(def -> !Set.of(HAND_BACK,ChannelTools.ASK_OWNER).contains(def.name())
                        || !grant.map(WorkTriggerMapper.Scope::requiresMembers).orElse(false))
                .filter(def -> !def.name().equals(HISTORY) || archives.available(scope.owner(),scope.conversationId(),scope.entry()))
                .filter(def -> !def.name().equals(CHECKPOINT) || history.progress(scope.conversationId()).isPresent())
                .map(def -> {
                Policy policy = "WORKER".equals(scope.entry()) ? Policy.CLOSE : readOnly(def.name()) ? Policy.READ : Policy.WRITE;
                return AgentTool.local(def, policy, (turn, step, call, args, stop) ->
                        service.executeWorkTool(turn, step, def.name(), call, args, stop));
            }).toList();
        };
    }
}
