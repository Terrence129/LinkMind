package com.linkmind.channel;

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
    public record Features(String application,Set<String> outgoing,Set<String> nativeReplies,ChannelText format) {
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
        options.add("ASK").add("IGNORE");
        instructions.append("""
                ASK privately forwards a question that needs the owner's decision. The answer can return to this chat.
                Use it to consult the owner on a participant's behalf. Supply a concise question in text.
                IGNORE silently ends your participation when the message addresses someone else, people take over or the exchange ends. Pass null text.
                """);
        if (!internal) {
            options.add("ACK");
            instructions.append("ACK is only for a reaction or acknowledgement of your reply. Stay silent and remain available. Pass null text.\n");
        }
        if (ownerFollowUp) {
            options.add("OWNER");
            instructions.append("""
                    OWNER routes this verified owner's current words to their personal assistant in this group.
                    Use for requests addressed to you that need personal context, tools or action, including
                    contacting another conversation. Pass null text. You cannot rewrite the request or grant permission.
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
