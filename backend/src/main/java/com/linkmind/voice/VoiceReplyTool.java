package com.linkmind.voice;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.channel.ChannelTools;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import com.linkmind.voice.VoiceService.Mode;

/** A turn-scoped presentation request. It cannot send, select a recipient or expose a voice id. */
@Component
record VoiceReplyTool(VoiceService voices, ToolExecution tools, ObjectMapper json, ChannelTools channels) implements AgentTool.Provider {
    // A second delivery needs a separate user decision, independent of voice style.
    static Mode delivery(String medium, String textCopy, Mode preference) {
        if ("TEXT".equals(medium)) return "DEFAULT".equals(textCopy) ? Mode.TEXT : null;
        if (!"VOICE".equals(medium)) return null;
        return switch (textCopy) {
            case "DEFAULT" -> preference == Mode.BOTH ? Mode.BOTH : Mode.VOICE;
            case "OMIT" -> Mode.VOICE;
            case "EXPLICITLY_REQUESTED" -> Mode.BOTH;
            default -> null;
        };
    }

    static String scriptGuidance(String dialect) {
        String opening = dialect.isEmpty() ? "直接说出要讲的内容。" :
                "直接用" + dialect + "创作整段口语，采用当地人自然的语序、虚词、语气和节奏。语音合成只负责发音，不会翻译或改变句法。";
        return opening + "明确要求逐字朗读时保留原文。最终回复全文将被朗读，不加发送确认、内容提要或发音说明。";
    }

    @Override public List<AgentTool> tools(AgentTool.Scope scope) {
        if (!scope.personal() && !"EXTERNAL".equals(scope.entry()) || !voices.enabled(scope.owner())) return List.of();
        var choice = voices.replyChoice(scope.owner(),scope.turn().turnId(),scope.webOwner(),channels::voiceReplies);
        if (choice == null || !choice.enabled()) return List.of();
        var schema = json.createObjectNode();
        schema.put("type","object").put("additionalProperties",false);
        var fields = schema.putObject("properties");
        fields.putObject("mode").put("type","string").putArray("enum").add("TEXT").add("VOICE");
        fields.putObject("textCopy").put("type","string")
                .put("description","DEFAULT follows the saved preference. OMIT for voice only. EXPLICITLY_REQUESTED only when the user asks for a separate written copy of the same words.")
                .putArray("enum").add("DEFAULT").add("OMIT").add("EXPLICITLY_REQUESTED");
        fields.putObject("allowSplit").put("type","boolean");
        var dialects = fields.putObject("dialect").put("type","string").putArray("enum").add("");
        SpeechStyle.dialects(choice.voice()).keySet().forEach(dialects::add);
        fields.putObject("tone").put("type","string").put("description","Short prosody direction only, up to 80 characters. No dialogue, dialect, names or private context.");
        schema.putArray("required").add("mode").add("textCopy").add("allowSplit").add("dialect").add("tone");
        var definition = new Definition("reply_format","""
                Choose the medium and spoken delivery of this turn's final reply. VOICE is a playable note.
                Prefer a single spoken reply. Do not repeat it in writing for convenience or to explain pronunciation.
                Use TEXT for material that needs to be read or copied. TEXT takes DEFAULT for textCopy.
                Only allow splitting with permission. The final reply is the entire script read aloud.
                Compose in the selected spoken variety from the start, preserving meaning and any verbatim request.
                Follow ongoing speech preferences in this conversation until changed. Empty dialect and tone
                mean ordinary delivery. Only listed dialects are available for this voice. Explain unsupported
                requests instead of substituting another dialect. TEXT takes empty dialect and tone.
                This does not send, change settings or choose a recipient. Owner permissions still apply.
                """,schema,1);
        return List.of(new AgentTool(definition,AgentTool.Policy.READ,call->{
            var args=call.arguments();
            String textCopy = args.path("textCopy").asString("");
            Mode mode = delivery(args.path("mode").asString(""),textCopy,choice.mode());
            var style = new SpeechStyle(args.path("dialect").asString(""),args.path("tone").asString("").strip());
            boolean valid=args.isObject() && args.size()==5 && mode!=null
                    && args.path("allowSplit").isBoolean() && args.path("dialect").isString() && args.path("tone").isString()
                    && style.valid(choice.voice()) && (mode!=Mode.TEXT || style.equals(SpeechStyle.DEFAULT));
            java.util.function.BooleanSupplier current = () -> choice.equals(
                    voices.replyChoice(scope.owner(),scope.turn().turnId(),scope.webOwner(),channels::voiceReplies));
            var permission=tools.authorizeTool(call.turn(),call.step(),call.id(),definition,false,valid,
                    call.budget().stopped(),current);
            if (!permission.acquired()) return permission.progress();
            var receipt=json.createObjectNode().put("mode",mode.name()).put("personal",scope.personal())
                    .put("textCopy",textCopy)
                    .put("dialect",style.dialect()).put("tone",style.tone())
                    .put("split",scope.personal() && args.path("allowSplit").asBoolean(false));
            if (mode != Mode.TEXT) {
                receipt.put("delivery","NOT_SENT").put("scriptGuidance",scriptGuidance(style.dialect()));
            }
            return tools.settleTool(call.turn(),call.id(),new AgentTool.Outcome("SUCCEEDED",null,receipt),
                    current);
        }));
    }
}
