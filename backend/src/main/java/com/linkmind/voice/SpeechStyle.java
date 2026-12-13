package com.linkmind.voice;

import java.util.*;

// Only the selected voice's capabilities are exposed. No user utterance is parsed here.
record SpeechStyle(String dialect, String tone) {
    static final SpeechStyle DEFAULT = new SpeechStyle("", "");
    private static final Map<String,Map<String,String>> BY_FAMILY = load();

    private static Map<String,Map<String,String>> load() {
        var bundle = ResourceBundle.getBundle("voice.dialects", Locale.ROOT);
        var groups = new HashMap<String,Map<String,String>>();
        for (var code : bundle.keySet()) {
            String[] fields = bundle.getString(code).split(",");
            for (int i=1; i<fields.length; i++)
                groups.computeIfAbsent(fields[i], ignored -> new TreeMap<>()).put(fields[0],code);
        }
        return groups;
    }

    static Map<String,String> dialects(String voice) {
        if (VoiceCatalog.multilingual(voice)) return BY_FAMILY.get("shared");
        if (VoiceCatalog.BUILTIN.stream().anyMatch(s -> s.id().equals(voice))) return Map.of();
        return BY_FAMILY.get("clone"); // Local profile ID, ownership is checked by VoiceService.resolve.
    }

    boolean valid(String voice) {
        return (dialect.isEmpty() || dialects(voice).containsKey(dialect))
                && tone.length() <= 80 && tone.chars().noneMatch(Character::isISOControl);
    }

    void apply(Map<String,Object> input, String voice) {
        if (!valid(voice)) throw SpeechCloud.invalid("当前音色不支持所选方言或语气，请更换音色或调整要求");
        String instruction = tone;
        if (!dialect.isEmpty()) {
            if (VoiceCatalog.multilingual(voice) && !voice.startsWith("plus:"))
                input.put("language_hints",List.of(dialects(voice).get(dialect)));
            else instruction = "请讲" + dialect + "。" + tone;
        }
        if (!instruction.isBlank()) input.put("instruction",instruction);
    }
}
