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
    static final String TARGETS = "read_observation_targets";
    static final String RECURRING = "accept_recurring_work";
    static final String CHANGE_SCHEDULE = "manage_schedule";
    static final String ACCEPT = "accept_work";
    static final String MANAGE = "manage_work";
    public static final String READ = "read_work";
    static final String HISTORY = "accept_history_work";
    static final String CHECKPOINT = "save_reading";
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
            tool(json, TARGETS, "List eligible read-only observation targets for an explicit private follow-up. Listing does not subscribe."),
            tool(json, RECURRING, "Schedule from the next match. Reports return to the originating chat (public in a group) or Web for Web requests. Use fixedText only for an explicitly requested constant message, otherwise null to run the goal. ISO days 1–7 "
                    + "(Mon–Sun), HH:mm, IANA zone. No date bounds or holiday exclusions. Confirm saved zone and next run.",
                    "title", "goal", "days", "time", "zone", "fixedText"),
            tool(json, CHANGE_SCHEDULE, "Change a recurring assignment at its current version. EDIT replaces all timing fields. MOVE sets time for "
                    + "the next date only. SKIP once. RUN now preserves the rule. PAUSE/RESUME/CANCEL apply to the whole "
                    + "assignment. Unused fields null.",
                    "workId", "version", "action", "days", "time", "zone"),
            tool(json, HISTORY, "Delegate a long review of one authorized thread. Use target UUID from find_conversations as thread. ISO offsets, from inclusive, "
                    + "until exclusive. Include exact delivery audience and limits. No subscription.",
                    "title", "goal", "thread", "from", "until"),
            tool(json, MANAGE, "Control one assignment at its current version. reply steers, queue waits, interrupt_and_send replaces the "
                    + "run, withdraw ends it. Only pause/resume allow empty text.",
                    "workId", "version", "action", "text"),
            tool(json, READ, "Read current questions, results, schedule and receipts for one assignment.", "workId"));
        worker = List.of(
            tool(json, CHECKPOINT, "Save a cumulative private note (≤6000 characters) with IDs, dates, corrections and gaps. Automatically "
                    + "advances this review.", "note"),
            tool(json, SCHEDULE, "Wait once until a future ISO time with UTC offset. Give the reason to resume.", "at", "reason"),
            ChannelTools.QUESTION,
            tool(json, WAIT, "Await an eventKey. Null skips a quiet recurring check. Set question only when an event must also be buffered while awaiting an owner decision.", "question", "eventKey"),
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
        return READ.equals(name) || TARGETS.equals(name);
    }

    static boolean scheduleTool(String name) {
        return RECURRING.equals(name) || CHANGE_SCHEDULE.equals(name);
    }

    public boolean valid(String name, JsonNode args) {
        if (!args.isObject()) return false;
        return switch (name) {
            case HISTORY -> args.size()==5 && validText(args,"title",90) && validText(args,"goal",6000)
                    && validText(args,"thread",1024) && validText(args,"from",64) && validText(args,"until",64);
            case CHECKPOINT -> args.size()==1 && validText(args,"note",6000);
            case RECURRING -> (args.has("fixedText") ? args.size()==6 && nullableText(args,"fixedText",2000) : args.size()==5)
                    && validText(args,"title",90) && validText(args,"goal",6000)
                    && WorkSchedule.from(args).isPresent();
            case CHANGE_SCHEDULE -> args.size()==6 && versioned(args)
                    && switch (args.path("action").asString("")) {
                        case "EDIT" -> WorkSchedule.from(args).isPresent();
                        case "MOVE" -> args.path("days").isNull() && args.path("zone").isNull() && validText(args,"time",5);
                        case "RUN","SKIP","PAUSE","RESUME","CANCEL" ->
                                args.path("days").isNull() && args.path("zone").isNull() && args.path("time").isNull();
                        default -> false;
                    };
            case TARGETS -> args.isEmpty();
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
            case "reply", "queue", "interrupt_and_send", "withdraw" -> validText(args, "text", 6000);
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
            var field = json.createObjectNode();
            boolean edit = CHANGE_SCHEDULE.equals(name);
            String type = switch (key) {
                case "version" -> "integer";
                case "days" -> "array";
                default -> "string";
            };
            if ("fixedText".equals(key) || WAIT.equals(name) || edit && Set.of("days", "time", "zone").contains(key))
                field.putArray("type").add(type).add("null");
            else field.put("type", type);
            if ("days".equals(key)) field.putObject("items").put("type", "integer").put("minimum", 1).put("maximum", 7);
            if ("action".equals(key)) field.set("enum", json.valueToTree(edit
                    ? List.of("EDIT", "MOVE", "SKIP", "RUN", "PAUSE", "RESUME", "CANCEL")
                    : List.of("reply", "queue", "pause", "resume", "interrupt_and_send", "withdraw")));
            return field;
        }, keys);
        return WAIT.equals(name) || ACCEPT.equals(name) ? new Definition(name,description,definition.parameters(),2) : definition;
    }

    @Bean
    AgentTool.Provider workCapabilities(WorkService service, ArchiveTools archives,
                                       HistoryWork history) {
        return scope -> {
            if (!scope.allowed() || (!scope.personal() && !"WORKER".equals(scope.entry()))
                    || "CHAT".equals(scope.entry()) && !scope.webOwner() || !service.available(scope)) return List.of();
            boolean schedules=!scope.ownerIngress() || service.scheduleAllowed(scope.turn(),null);
            return forEntry(scope.entry()).stream()
                .filter(def -> scope.webOwner() || !TARGETS.equals(def.name()))
                .filter(def -> schedules || !scheduleTool(def.name()))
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
