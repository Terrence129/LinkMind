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
    private final ConversationSchema schema;
    private final LocalAccess access;
    private final ModelCatalog models;
    private final ObjectMapper json;
    private final RuntimeSettings runtime;
    private final ModelClient modelClient;

    public ConversationController(ConversationStore store, ConversationSchema schema, LocalAccess access,
                                  ModelCatalog models, ObjectMapper json, RuntimeSettings runtime, ModelClient modelClient) {
        this.store = store;
        this.schema = schema;
        this.access = access;
        this.models = models;
        this.json = json;
        this.runtime = runtime;
        this.modelClient = modelClient;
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

    /**
     * Stores a user message for background processing and returns its message and turn IDs with HTTP 202.
     * The message can join the latest unfinished turn if it uses the same provider and model.
     * Retrying with the same client message ID, text, and model choice returns the original receipt.
     */
    @PostMapping(value = "/conversations/{id}/turns", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    Receipt submit(HttpServletRequest request, @PathVariable UUID id, @RequestBody Submission input) {
        return store.submit(owner(request), id, input);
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
