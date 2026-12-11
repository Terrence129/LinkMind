package com.linkmind.channel;

import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class WechatTools {
    public static final String DECIDE = "decide_wechat_message";
    private final Definition decision;

    WechatTools(ObjectMapper json) {
        decision = new Definition(DECIDE, """
                Use ASK to privately ask the LinkMind owner for information or a decision, or IGNORE to
                stay silent. For ASK supply a concise question for the owner. For IGNORE use null.
                An ordinary reply is your final answer in the conversation.
                """, json.readTree("""
                {"type":"object","additionalProperties":false,"properties":{
                  "decision":{"type":"string","enum":["ASK","IGNORE"]},
                  "text":{"type":["string","null"]}
                },"required":["decision","text"]}
                """), 1);
    }

    public Definition decision() {
        return decision;
    }
}
