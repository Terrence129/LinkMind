package com.linkmind.conversation.tool;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.model.ModelCatalog.Choice;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Read-only profile assembled from versioned Markdown sections and trusted turn state. */
public final class AgentProfile {
    public static final String TOOL_NAME = "get_agent_profile";
    private static final String CURRENT_MODEL = "current_model";
    private final Map<String, Section> sections;

    AgentProfile() {
        this(loadMarkdown());
    }

    AgentProfile(String markdown) {
        var parsed = new LinkedHashMap<String, Section>();
        String[] chunks = markdown.split("(?m)^## ");
        for (int i = 1; i < chunks.length; i++) {
            String[] lines = chunks[i].split("\\R", 3);
            String id = lines[0].strip();
            if (!id.matches("[a-z][a-z0-9_]*") || CURRENT_MODEL.equals(id)
                    || lines.length < 3 || lines[2].isBlank()) {
                throw new IllegalArgumentException("Invalid agent profile section: " + id);
            }
            Audience audience = switch (lines[1].strip()) {
                case "<!-- audience: public -->" -> Audience.PUBLIC;
                case "<!-- audience: owner -->" -> Audience.OWNER;
                default -> throw new IllegalArgumentException("Invalid audience for agent profile section: " + id);
            };
            if (parsed.putIfAbsent(id, new Section(audience, lines[2].strip())) != null) {
                throw new IllegalArgumentException("Duplicate agent profile section: " + id);
            }
        }
        if (!parsed.containsKey("identity")) throw new IllegalArgumentException("Agent profile requires an identity section");
        sections = Collections.unmodifiableMap(parsed);
    }

    Definition definition(ObjectMapper json, boolean owner) {
        var parameters = json.createObjectNode().put("type", "object").put("additionalProperties", false);
        var field = parameters.putObject("properties").putObject("section").put("type", "string")
                .put("description", "The single relevant topic. Fetch another topic only when needed.");
        var choices = field.putArray("enum");
        sections.forEach((id, section) -> {
            if (section.visibleTo(owner)) choices.add(id);
        });
        choices.add(CURRENT_MODEL);
        parameters.putArray("required").add("section");
        return new Definition(TOOL_NAME,
                "Read maintained facts about the assistant or Yaqi's views. For self-introduction use identity and answer briefly in your own words. "
                + "Use current_model to identify only the model answering this turn; previous turns keep their own model assignments. "
                + "Attribute research to Yaqi, keep its scenarios conditional, and quote its Chinese excerpts when asked for original wording. "
                + "Use capability records and current channel state when asked what can be done now. Reuse adequate facts from the conversation.",
                parameters, 2);
    }

    Optional<ObjectNode> read(ObjectMapper json, JsonNode args, boolean owner, Choice choice) {
        if (!args.isObject() || args.size() > 1 || (!args.isEmpty() && !args.path("section").isString())) {
            return Optional.empty();
        }
        String id = args.path("section").asString("identity");
        var result = json.createObjectNode().put("section", id);
        if (CURRENT_MODEL.equals(id)) {
            result.putObject("currentModel").put("provider", choice.provider()).put("id", choice.model());
        } else {
            Section section = sections.get(id);
            if (section == null || !section.visibleTo(owner)) return Optional.of(json.createObjectNode().put("status", "NOT_AVAILABLE"));
            result.put("content", section.markdown());
        }
        return Optional.of(result);
    }

    @Component
    static final class Lookup implements LocalReadTool {
        private final AgentProfile profile = new AgentProfile();
        private final ObjectMapper json;
        private final ChannelMapper channel;
        private final Definition shared, owner;

        Lookup(ObjectMapper json, ChannelMapper channel) {
            this.json = json;
            this.channel = channel;
            shared = profile.definition(json, false);
            owner = profile.definition(json, true);
        }

        public Definition definition() { return shared; }
        public Definition definition(Scope scope) { return scope.webOwner() ? owner : shared; }

        public boolean available(Scope scope) {
            return switch (scope.entry()) {
                case "MAIN", "CHAT", "EXTERNAL" -> true;
                default -> false;
            };
        }

        public Optional<JsonNode> read(Scope scope, JsonNode args) {
            return profile.read(json, args, scope.webOwner(), scope.choice()).map(receipt -> {
                if ("external_collaboration".equals(receipt.path("section").asString(""))) {
                    var channel = receipt.putObject("channelState").put("entry", scope.entry());
                    if (scope.webOwner()) {
                        var routes=this.channel.connections(scope.owner()).stream().filter(ChannelMapper.Connection::enabled).toList();
                        var accounts=channel.putArray("accounts");
                        boolean enabled=false;
                        for (var c:routes) {
                            var grant=this.channel.permissions(scope.owner(),c.id()).orElseThrow();
                            var item=accounts.addObject().put("application",c.application())
                                    .put("accountHistory",grant.archiveRead()).put("media",grant.mediaRead())
                                    .put("initiate",grant.canInitiate()).put("directSend",grant.directSend())
                                    .put("channelAutoReplyEnabled",grant.receiveReplies());
                            enabled |= grant.receiveReplies();
                            if (routes.size()==1) channel.setAll(item);
                        }
                        channel.put("channelAutoReplyEnabled",enabled);
                    }
                }
                return receipt;
            });
        }
    }

    private static String loadMarkdown() {
        try {
            return new ClassPathResource("agent-profile.md").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException("Cannot read agent-profile.md", error);
        }
    }

    private enum Audience { PUBLIC, OWNER }

    private record Section(Audience audience, String markdown) {
        boolean visibleTo(boolean owner) {
            return audience == Audience.PUBLIC || owner;
        }
    }
}
