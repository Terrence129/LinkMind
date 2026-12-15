package com.linkmind.channel;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import tools.jackson.databind.ObjectMapper;

@Component
public class ChannelTools {
    public static final String DECIDE = "decide_reply";
    public static final String ASK_OWNER = "ask_owner";
    public static final Definition QUESTION = AgentTool.define(ASK_OWNER,
            "Privately ask the owner one necessary question and wait. Describe the decision in context. "
            + "Resolve routine details within the existing grant. A question never authorizes an action.",
            key -> tools.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("type","string"),"question");

    public record Features(String application,Set<String> outgoing,Set<String> nativeReplies,ChannelText format,
                           java.util.function.Supplier<String> sendBlock) {
        public Features(String application,Set<String> outgoing,Set<String> nativeReplies,ChannelText format) {
            this(application,outgoing,nativeReplies,format,()->null);
        }
        public Features {
            outgoing=Set.copyOf(outgoing);
            nativeReplies=Set.copyOf(nativeReplies);
        }
    }

    private final Map<String,Features> capabilities;
    private final ObjectMapper json;

    public ChannelTools(ObjectMapper json,List<Features> features) {
        this.json=json;
        capabilities=features.stream().collect(Collectors.toUnmodifiableMap(Features::application,f -> f));
    }

    public Definition decision(String application, boolean internal) {
        return decision(application,internal,false);
    }

    public Definition decision(String application, boolean internal, boolean ownerFollowUp) {
        var options = json.createArrayNode();
        var instructions = new StringBuilder();
        options.add("IGNORE");
        instructions.append("IGNORE silently ends participation. Pass null text.\n");
        if (!internal) {
            options.add("ACK");
            instructions.append("ACK is only for a reaction or acknowledgement of your reply. Stay silent and remain available. Pass null text.\n");
        }
        if (ownerFollowUp) {
            options.add("OWNER");
            instructions.append("""
                    OWNER routes this verified owner's current words to their personal assistant in this group.
                    Use for requests addressed to you that need personal context, tools or action, including
                    reading avatars, social posts or contacting another conversation. Pass null text. You cannot rewrite the request or grant permission.
                    """);
        }
        var features=capabilities.get(application);
        if (!internal && features!=null && !features.nativeReplies().isEmpty()) {
            features.nativeReplies().stream().sorted().forEach(options::add);
            instructions.append("""
                    QUOTE replies to the actual message, MENTION notifies its sender in this group,
                    QUOTE_AND_MENTION does both. Supply the response body in text.
                    """);
        }
        var schema=json.createObjectNode().put("type","object").put("additionalProperties",false);
        var fields=schema.putObject("properties");
        fields.putObject("decision").put("type","string").set("enum",options);
        var text = fields.putObject("text");
        text.putArray("type").add("string").add("null");
        schema.putArray("required").add("decision").add("text");
        return new Definition(DECIDE,instructions.toString(),schema,1);
    }

    public String sendBlock(String application) {
        var features=capabilities.get(application);
        return features==null ? null : features.sendBlock().get();
    }

    public ChannelText format(String application) {
        var features = capabilities.get(application);
        return features == null ? ChannelText.MARKDOWN : features.format();
    }

    public boolean supports(String application,String action) {
        var features=capabilities.get(application);
        return features!=null && features.outgoing().contains(action);
    }

    public boolean nativeReply(String application,String style) {
        var features=capabilities.get(application);
        return features!=null && features.nativeReplies().contains(style);
    }

    public boolean hasActions(String application) {
        var features=capabilities.get(application);
        return features!=null && features.outgoing().stream().anyMatch(a -> !Set.of("TEXT","MENTION","QUOTE","MENTION_ALL").contains(a));
    }
}
