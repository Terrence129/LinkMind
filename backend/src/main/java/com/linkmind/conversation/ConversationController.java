package com.linkmind.conversation;

import com.linkmind.conversation.ConversationStore.*;
import com.linkmind.local.LocalAccess;
import com.linkmind.model.ModelCatalog;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelClient;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class ConversationController {
    private final ConversationStore store;
    private final WorkService assignments;
    private final ConversationSchema schema;
    private final LocalAccess access;
    private final ModelCatalog models;
    private final ObjectMapper json;
    private final RuntimeSettings runtime;
    private final ModelClient modelClient;
    private final String fixtureKey;

    public ConversationController(ConversationStore store, WorkService assignments, ConversationSchema schema, LocalAccess access,
                                  ModelCatalog models, ObjectMapper json, RuntimeSettings runtime, ModelClient modelClient,
                                  org.springframework.core.env.Environment environment,
                                  @org.springframework.beans.factory.annotation.Value("${linkmind.replay.tool-key}") String fixtureKey) {
        this.store = store;
        this.assignments = assignments;
        this.schema = schema;
        this.access = access;
        this.models = models;
        this.json = json;
        this.runtime = runtime;
        this.modelClient = modelClient;
        this.fixtureKey = environment.matchesProfiles("replay", "model-integration") ? fixtureKey : "";
    }

    /** Lists the configured provider and model choices for a signed-in user. */
    @GetMapping("/models")
    List<ModelCatalog.AvailableModel> models(HttpServletRequest request) {
        access.requireOwner(request);
        return models.availableModels();
    }

    /** Lists the owner's conversations, including the main conversation, most recently updated first. */
    @GetMapping("/conversations")
    List<Conversation> conversations(HttpServletRequest request) {
        return store.list(owner(request));
    }

    /** Creates an empty regular chat for the owner and returns it with HTTP 201. */
    @PostMapping("/conversations")
    @ResponseStatus(HttpStatus.CREATED)
    Conversation create(HttpServletRequest request) {
        return store.create(owner(request));
    }

    /** Returns the owner's main assistant conversation, creating it on first use. */
    @PostMapping("/conversations/main")
    Conversation main(HttpServletRequest request) {
        return store.main(owner(request));
    }

    /** Returns a consistent snapshot of the conversation, its messages, and its turns with event cursors. */
    @GetMapping("/conversations/{id}/messages")
    History history(HttpServletRequest request, @PathVariable UUID id) {
        return store.history(owner(request), id);
    }

    @GetMapping("/turns/{turn}/memory-sources/{operation}")
    List<MemoryCitation> memorySources(HttpServletRequest request, @PathVariable UUID turn, @PathVariable UUID operation) {
        return store.memorySources(owner(request),turn,operation);
    }

    @GetMapping("/turns/{turn}/memory-activity")
    List<MemoryActivity.Entry> memoryActivity(HttpServletRequest request, @PathVariable UUID turn) {
        return store.memoryActivity(owner(request), turn);
    }

    @GetMapping("/memory/overview")
    ResponseEntity<JsonNode> memoryOverview(HttpServletRequest request,@RequestParam(required=false) UUID after) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(store.memoryOverview(owner(request),after));
    }

    @GetMapping("/memory/imports/{id}")
    JsonNode importReceipt(HttpServletRequest request, @PathVariable UUID id) {
        return requireImport(store.importReceipt(owner(request),id));
    }

    @PostMapping("/memory/imports/{id}/stop")
    JsonNode stopImport(HttpServletRequest request, @PathVariable UUID id) {
        return requireImport(store.stopImport(owner(request),id));
    }

    @PostMapping("/memory/imports/{id}/resume")
    JsonNode resumeImport(HttpServletRequest request, @PathVariable UUID id) {
        return requireImport(store.resumeImport(owner(request),id));
    }

    private JsonNode requireImport(JsonNode receipt) {
        if ("NOT_AVAILABLE".equals(receipt.path("status").asString())) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if ("MEMORY_PROCESSING_DISABLED".equals(receipt.path("status").asString())) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        return receipt;
    }

    /** Stores the user's delivery choice and returns the durable message and turn IDs. */
    @PostMapping(value = "/conversations/{id}/turns", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Receipt submit(HttpServletRequest request, @PathVariable UUID id, @RequestBody Submission input) {
        // 先提交数据库事务，再通知本进程中的模型连接。连接中断后仍能查到发送回执。
        Receipt receipt = store.submit(owner(request), id, input);
        if (input.delivery() == Delivery.INTERRUPT_AND_SEND) {
            modelClient.cancel(input.targetTurnId());
        } else if (input.delivery() == Delivery.STEER && receipt.turnId().equals(input.targetTurnId())) {
            modelClient.steer(receipt.turnId(), store.steerThrough(receipt.turnId()));
        }
        return receipt;
    }

    @PostMapping("/conversations/{id}/queue/{messageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void changeQueue(HttpServletRequest request, @PathVariable UUID id, @PathVariable UUID messageId,
                     @RequestBody QueueChange change) {
        UUID target = store.changeQueue(owner(request), id, messageId, change);
        if (target != null) modelClient.steer(target, store.steerThrough(target));
    }

    /** Returns the turn's current state and its saved assistant replies, including partial output. */
    @GetMapping("/turns/{id}")
    TurnView turn(HttpServletRequest request, @PathVariable UUID id) {
        return store.view(owner(request), id);
    }

    /**
     * Cancels a queued or running turn and returns its current snapshot.
     * Saved replies are retained, and a turn that has already ended keeps its state.
     */
    @PostMapping("/turns/{id}/cancel")
    Snapshot cancel(HttpServletRequest request, @PathVariable UUID id,
                    @RequestBody(required = false) Stop input) {
        Snapshot result = store.cancel(owner(request), id, input == null ? null : input.renderedThrough());
        if (result.state().equals("CANCELLED")) modelClient.cancel(id);
        return result;
    }

    @PostMapping("/turns/{id}/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, UUID> resume(HttpServletRequest request, @PathVariable UUID id, @RequestBody Recovery input) {
        return Map.of("turnId", store.recover(owner(request), id, input.operationId()));
    }

    @PostMapping("/conversations/{id}/fork")
    @ResponseStatus(HttpStatus.CREATED)
    ForkReceipt fork(HttpServletRequest request, @PathVariable UUID id, @RequestBody ForkRequest input) {
        return store.fork(owner(request), id, input);
    }

    @GetMapping("/conversations/search")
    SearchPage search(HttpServletRequest request, @RequestParam String q,
                      @RequestParam(required = false) java.time.OffsetDateTime before,
                      @RequestParam(required = false) UUID beforeId) {
        return store.search(owner(request), q, before, beforeId);
    }

    @PostMapping("/conversations/{id}/organize")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void organize(HttpServletRequest request, @PathVariable UUID id, @RequestBody Organize input) {
        store.changeHistory(owner(request), id, input.action());
    }

    record Organize(String action) {}

    @GetMapping("/conversations/{id}/work")
    List<WorkView> work(HttpServletRequest request, @PathVariable UUID id,
                        @RequestParam(defaultValue = "false") boolean openOnly) {
        return assignments.workItems(owner(request), id, openOnly);
    }

    @GetMapping("/work/{id}")
    WorkView workItem(HttpServletRequest request, @PathVariable UUID id) {
        return assignments.viewWork(owner(request), id);
    }

    @PostMapping("/work/{id}/reply")
    WorkView reply(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkReply input) {
        return assignments.replyWork(owner(request), id, input);
    }

    @PostMapping("/work/{id}/control")
    WorkView controlWork(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkCommand input) {
        return assignments.controlWork(owner(request), id, input);
    }

    @PostMapping("/work/{id}/queue/{messageId}")
    WorkView changeWorkQueue(HttpServletRequest request, @PathVariable UUID id, @PathVariable UUID messageId,
                             @RequestBody QueueChange input) {
        WorkView result = assignments.changeWorkQueue(owner(request), id, messageId, input);
        if (input.action() == QueueAction.STEER && result.activeTurnId() != null) {
            modelClient.steer(result.activeTurnId(), store.steerThrough(result.activeTurnId()));
        }
        return result;
    }

    @PostMapping("/work/{id}/reasoning")
    WorkView workReasoning(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkReasoning input) {
        return assignments.setWorkReasoning(owner(request), id, input.version(), input.reasoningEffort());
    }

    record WorkReasoning(long version, String reasoningEffort) {}

    @PostMapping("/work/{id}/withdraw")
    WorkView withdraw(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkVersion input) {
        return assignments.withdrawWork(owner(request), id, input.version());
    }

    @PostMapping("/work/{id}/resume")
    WorkView continueWork(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkVersion input) {
        return assignments.resumeWork(owner(request), id, input.version());
    }

    @PostMapping("/replay/work/{id}/event")
    WorkView event(HttpServletRequest request, @PathVariable UUID id, @RequestBody WorkEvent input,
                   @RequestHeader(value = "X-LinkMind-Replay-Key", defaultValue = "") String key) {
        if (fixtureKey.isBlank() || !java.security.MessageDigest.isEqual(fixtureKey.getBytes(StandardCharsets.UTF_8),
                key.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        return assignments.workEvent(owner(request), id, input);
    }

    record WorkVersion(long version) {}

    @GetMapping("/conversation-settings")
    RuntimeSettings.View readSettings(HttpServletRequest request, @RequestParam String provider, @RequestParam String model) {
        String owner = owner(request);
        Choice choice = new Choice(provider, model);
        return runtime.view(owner, choice, models.settings(choice));
    }

    @PutMapping("/conversation-settings")
    RuntimeSettings.View saveSettings(HttpServletRequest request, @RequestParam String provider, @RequestParam String model,
                                      @RequestBody RuntimeSettings.Update input) {
        String owner = owner(request);
        Choice choice = new Choice(provider, model);
        return runtime.save(owner, choice, models.settings(choice), input);
    }

    record Stop(Long renderedThrough) {}
    record Recovery(UUID operationId) {}

    /**
     * Streams saved turn events after the requested cursor using server-sent events.
     * The {@code Last-Event-ID} header takes precedence over the {@code after} query parameter.
     * Returns HTTP 204 when the turn has ended and the client is already caught up.
     */
    @GetMapping(value = "/turns/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<StreamingResponseBody> subscribe(HttpServletRequest request, HttpServletResponse response,
                                                    @PathVariable UUID id, @RequestParam(defaultValue = "0") long after,
                                                    @RequestHeader(value = "Last-Event-ID", required = false) Long resumed) {
        String owner = owner(request);
        Snapshot snapshot = store.ownedTurn(owner, id);
        long cursor = resumed == null ? after : resumed;
        store.checkCursor(snapshot, cursor);
        if (cursor == snapshot.cursor() && snapshot.terminal()) {
            return ResponseEntity.noContent().build();
        }

        var session = request.getSession(false);
        return ResponseEntity.ok().header("X-Accel-Buffering", "no")
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(output -> {
                    try {
                        send(output, response, "retry: 700\n\n");
                        long lastSeen = cursor;
                        long streamEnd = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                        long heartbeat = System.nanoTime();
                        while (System.nanoTime() < streamEnd && owner.equals(access.owner(session))) {
                            List<Event> batch = store.events(owner, id, lastSeen);
                            for (Event event : batch) {
                                send(output, response, "id: " + event.sequence() + "\ndata: " + json.writeValueAsString(event) + "\n\n");
                                lastSeen = event.sequence();
                                if (event.kind().equals("terminal")) {
                                    return;
                                }
                            }
                            if (batch.isEmpty()) {
                                if (System.nanoTime() >= heartbeat) {
                                    send(output, response, ": keepalive\n\n");
                                    heartbeat = System.nanoTime() + Duration.ofSeconds(4).toNanos();
                                }
                                Thread.sleep(50);
                            }
                        }
                    } catch (InterruptedException shutdown) {
                        Thread.currentThread().interrupt();
                    } catch (IOException | DataAccessException | ResponseStatusException disconnected) {
                        // The next connection resumes from the last event the browser received.
                    }
                });
    }

    private String owner(HttpServletRequest request) {
        String owner = access.requireOwner(request);
        try {
            schema.ensureReady();
        } catch (org.flywaydb.core.api.FlywayException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "对话数据库暂不可用");
        }
        return owner;
    }

    private static void send(OutputStream output, HttpServletResponse response, String value) throws IOException {
        output.write(value.getBytes(StandardCharsets.UTF_8));
        // Spring MVC can wrap the body in a non-flushing stream. Commit each SSE frame at the servlet.
        response.flushBuffer();
    }

    @RestControllerAdvice(basePackages = "com.linkmind")
    static class ApiErrors {
        @ExceptionHandler(ResponseStatusException.class)
        ResponseEntity<Map<String, String>> expected(ResponseStatusException error) {
            String message = error.getReason() == null ? "请求失败" : error.getReason();
            return ResponseEntity.status(error.getStatusCode()).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", message));
        }

        @ExceptionHandler(DataAccessException.class)
        ResponseEntity<Map<String, String>> unavailable() {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON).body(Map.of("message", "对话数据库暂不可用"));
        }
    }
}
