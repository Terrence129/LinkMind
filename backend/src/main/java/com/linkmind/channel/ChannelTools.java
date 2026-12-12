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

    public Definition decision(String application, boolean internal, boolean requiresDecision) {
        var options = json.createArrayNode();
        var instructions = new StringBuilder();
        options.add("ASK").add("IGNORE");
        instructions.append("""
                ASK requests a missing decision from the owner. Supply a concise question in text.
                IGNORE drops the request entirely, with no answer anywhere. Pass null text.
                """);
        if (requiresDecision) {
            options.add("REPLY");
            instructions.append("Call this tool to finish. REPLY sends text to this group. Plain final text is discarded.\n");
        } else {
            instructions.append("An ordinary final answer replies in the current conversation.\n");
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
