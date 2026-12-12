package com.linkmind.conversation.work;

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

    WorkTools(ObjectMapper json) {
        main = List.of(
            tool(json, ACCEPT, "Accept an explicit user delegation that should outlive this conversation turn. "
                    + "The work gets a separate worker. Supply its goal, constraints, and any prerequisites from this request.",
                    """
                    {"title":{"type":"string"},"goal":{"type":"string"}}
                    """, "\"title\",\"goal\""),
            tool(json, HISTORY, """
                    Accept one delegated review of a saved conversation over a fixed interval. No ongoing subscription.
                    Supply threadId from find_conversations, inclusive from and exclusive until (ISO times with offsets).
                    Use for long scans with checkpoints. Include the owner's delivery instructions and exact intended audience
                    in the goal. Only existing history permission is usable. This worker cannot read other threads.
                    """, """
                    {"title":{"type":"string"},"goal":{"type":"string"},"thread":{"type":"string"},"from":{"type":"string"},"until":{"type":"string"}}
                    """, "\"title\",\"goal\",\"thread\",\"from\",\"until\""),
            tool(json, MANAGE, "Control one existing delegated work item by its current id and version. "
                    + "Use reply to answer or steer that work, queue when the user asks to wait until its current run finishes, "
                    + "pause to stop it for now, resume to continue it, interrupt_and_send to stop its current run and continue "
                    + "with a replacement instruction, or withdraw to end the delegation. Clarify ambiguous targets. "
                    + "Pause and resume accept empty text. Pass any new instructions with resume.",
                    """
                    {"workId":{"type":"string"},"version":{"type":"integer"},"action":{"type":"string","enum":["reply","queue","pause","resume","interrupt_and_send","withdraw"]},
                     "text":{"type":"string"}}
                    """, "\"workId\",\"version\",\"action\",\"text\""),
            tool(json, READ, "Read the current visible questions, answers, and result of a delegated work item.",
                    """
                    {"workId":{"type":"string"}}
                    """, "\"workId\""));
        worker = List.of(
            tool(json, CHECKPOINT, """
                    Save a cumulative private working note for the batch just read (up to 6000 characters), including
                    important message IDs, corrections and gaps. Ends this step and resumes the same assignment automatically,
                    including after the last batch. No publication, approval or completion.
                    """, """
                    {"note":{"type":"string"}}
                    """, "\"note\""),
            tool(json, SCHEDULE, "Wait until a future ISO 8601 instant with UTC offset within the delegated scope. "
                    + "Supply the reason to resume. One wake-up only. Waiting releases the worker.",
                    """
                    {"at":{"type":"string"},"reason":{"type":"string"}}
                    """, "\"at\",\"reason\""),
            tool(json, WAIT, "Pause this work. Supply a question if the user must decide and an event key if waiting "
                    + "for a registered external event. A question is published in the user's original conversation.",
                    """
                    {"question":{"type":["string","null"]},"eventKey":{"type":["string","null"]}}
                    """, "\"question\",\"eventKey\""),
            tool(json, REPORT, "Deliver the completed result to the user's original conversation and close this work. "
                    + "Include the result and any evidence or limitations in the text.",
                    """
                    {"text":{"type":"string"}}
                    """, "\"text\""),
            tool(json, UPDATE, "Send a progress update to the owner and keep this ongoing assignment open for more input. "
                    + "Use it for a material change the owner asked to hear about. Include the source and what is confirmed.",
                    """
                    {"text":{"type":"string"}}
                    """, "\"text\""),
            tool(json, HAND_BACK, "Return the latest directed human input to the main assistant when the request is outside "
                    + "this work's scope. Give a concise reason. Use waiting for a decision that is within this work's scope.",
                    """
                    {"text":{"type":"string"}}
                    """, "\"text\""));
    }

    List<Definition> forEntry(String entry) {
        return switch (entry) {
            case "MAIN" -> main;
            case "WORKER" -> worker;
            default -> List.of();
        };
    }

    public boolean contains(String name) {
        return Set.of(ACCEPT, HISTORY, CHECKPOINT, MANAGE, READ, SCHEDULE, WAIT, REPORT, UPDATE, HAND_BACK).contains(name);
    }

    Optional<Definition> find(String entry, String name) {
        return forEntry(entry).stream().filter(tool -> tool.name().equals(name)).findFirst();
    }

    public boolean closesTurn(String name) {
        return Set.of(CHECKPOINT, SCHEDULE, WAIT, REPORT, UPDATE, HAND_BACK).contains(name);
    }

    public boolean readOnly(String name) {
        return READ.equals(name);
    }

    public boolean valid(String name, JsonNode args) {
        if (!args.isObject()) return false;
        return switch (name) {
            case HISTORY -> args.size()==5 && validText(args,"title",90) && validText(args,"goal",6000)
                    && validText(args,"thread",1024) && validText(args,"from",64) && validText(args,"until",64);
            case CHECKPOINT -> args.size()==1 && validText(args,"note",6000);
            case ACCEPT -> args.size() == 2 && validText(args, "title", 90) && validText(args, "goal", 6000);
            case READ -> args.size() == 1 && id(args) != null;
            case MANAGE -> args.size() == 4 && id(args) != null && args.path("version").isIntegralNumber()
                    && args.path("version").canConvertToLong() && args.path("version").asLong() > 0
                    && validManagement(args);
            case SCHEDULE -> args.size()==2 && validText(args,"at",64) && validText(args,"reason",1000);
            case WAIT -> args.size() == 2 && nullableText(args, "question", 2000) && nullableText(args, "eventKey", 120)
                    && !(args.path("question").isNull() && args.path("eventKey").isNull());
            case REPORT, UPDATE, HAND_BACK -> args.size() == 1 && validText(args, "text", 6000);
            default -> false;
        };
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

    private static Definition tool(ObjectMapper json, String name, String description, String properties, String required) {
        var schema = json.readTree("""
                {"type":"object","properties":%s,"required":[%s],"additionalProperties":false}
                """.formatted(properties, required));
        return new Definition(name, description, schema, 1);
    }

    @Bean
    AgentTool.Provider workCapabilities(WorkService service, ArchiveTools archives,
                                       HistoryWork history) {
        return scope -> forEntry(scope.entry()).stream()
                .filter(def -> !def.name().equals(HISTORY) || archives.available(scope.owner(),scope.conversationId(),scope.entry()))
                .filter(def -> !def.name().equals(CHECKPOINT) || history.progress(scope.conversationId()).isPresent())
                .map(def -> {
            Policy policy = closesTurn(def.name()) ? Policy.CLOSE : readOnly(def.name()) ? Policy.READ : Policy.WRITE;
            return AgentTool.local(def, policy, service::executeWorkTool);
        }).toList();
    }
}
