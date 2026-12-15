package com.linkmind.model.chat;

import java.util.regex.Pattern;

/** DSML in content is provider markup. Only structured tool_calls can request execution. */
public final class DeepSeekText {
    private static final Pattern TAG = Pattern.compile(
            "<(/?)([|｜]{1,2})DSML\\2\\s*(calls|tool_calls?|function_calls|invoke|parameter)(?:\\s[^<>]*)?>");
    private String suffix = "";
    private String hidden;

    DeepSeekText() {}

    /** Old replies may end with orphan terminators. Keep selection offsets in the original prefix. */
    public static String history(String text) {
        if (text == null || !text.contains("DSML")) return text;
        String result = text;
        while (true) {
            int start = result.lastIndexOf("</");
            if (start < 0 || !TAG.matcher(result.substring(start).stripTrailing()).matches()) return result;
            result = result.substring(0, start).stripTrailing();
        }
    }

    String accept(String delta, boolean end) {
        if (suffix.isEmpty() && !delta.contains("<")) return hidden == null ? delta : "";
        String input = suffix + delta;
        suffix = "";
        var result = new StringBuilder();
        var tag = TAG.matcher(input);
        int start = 0;
        for (int i = input.indexOf('<'); i >= 0; i = input.indexOf('<', start)) {
            if (hidden == null) result.append(input, start, i);
            if (tag.region(i, input.length()).lookingAt()) {
                String name = tag.group(3);
                if (tag.group(1).isEmpty()) {
                    if (hidden == null) hidden = name;
                } else if (name.equals(hidden)) hidden = null;
                start = tag.end();
            } else if (tag.hitEnd() && (!end || input.substring(i).contains("DSML"))) {
                // A tag can span multiple SSE events. Never emit its prefix early.
                suffix = input.substring(i);
                return result.toString();
            } else {
                if (hidden == null) result.append('<');
                start = i + 1;
            }
        }
        if (hidden == null) result.append(input, start, input.length());
        return result.toString();
    }
}
