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
    public record Features(String application,Set<String> outgoing,Set<String> nativeReplies) {
        public Features {
            outgoing=Set.copyOf(outgoing);
            nativeReplies=Set.copyOf(nativeReplies);
        }
    }

    private final Map<String,Features> capabilities;
    private final Definition decision;
    private final Definition plain;

    public ChannelTools(ObjectMapper json,List<Features> features) {
        capabilities=features.stream().collect(Collectors.toUnmodifiableMap(Features::application,f -> f));
        plain=new Definition(DECIDE, """
                Ordinary final text replies to this conversation. Use ASK with a private question for
                the owner, or IGNORE with null text to stay silent.
                """, json.readTree("""
                {"type":"object","additionalProperties":false,"properties":{
                  "decision":{"type":"string","enum":["ASK","IGNORE"]},"text":{"type":["string","null"]}
                },"required":["decision","text"]}
                """),1);
        decision = new Definition(DECIDE, """
                Use ASK to privately ask the LinkMind owner for information or a decision, or IGNORE to
                stay silent. For ASK supply a concise question for the owner. For IGNORE use null.
                An ordinary reply is your final answer in the conversation. Only on an actual incoming message,
                use QUOTE for a native reply to that message, MENTION to notify its sender in the same group,
                or QUOTE_AND_MENTION to do both with one text. Supply just the response body as text.
                Never use these options to execute an internal instruction.
                """, json.readTree("""
                {"type":"object","additionalProperties":false,"properties":{
                  "decision":{"type":"string","enum":["ASK","IGNORE","QUOTE","MENTION","QUOTE_AND_MENTION"]},
                  "text":{"type":["string","null"]}
                },"required":["decision","text"]}
                """), 1);
    }

    public Definition decision(String application, boolean internal) {
        var features=capabilities.get(application);
        return internal || features==null || features.nativeReplies().isEmpty() ? plain : decision;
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
