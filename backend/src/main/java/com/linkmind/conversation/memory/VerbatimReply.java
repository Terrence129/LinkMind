package com.linkmind.conversation.memory;

import java.util.Optional;

/** Select a contiguous span using literal boundaries supplied by the model. Ambiguity never selects silently. */
final class VerbatimReply {
    static Optional<String> extract(String source, String excerpt, String before, String after) {
        if (!excerpt.isEmpty()) {
            // All three model-selected spans must be adjacent in the actual source.
            // Empty boundaries explicitly select the beginning or end of that message.
            int offset=source.indexOf(before+excerpt+after);
            if (offset<0 || (before.isEmpty() && offset!=0)) return Optional.empty();
            int start=offset+before.length();
            int end=start+excerpt.length();
            if (after.isEmpty() && end!=source.length()) return Optional.empty();
            return Optional.of(source.substring(start,end));
        }
        if (before.isEmpty() && after.isEmpty()) return Optional.empty();
        int start=0;
        if (!before.isEmpty()) {
            int index=source.indexOf(before);
            if (index<0 || source.indexOf(before,index+1)>=0) return Optional.empty();
            start=index+before.length();
        }
        int end=source.length();
        if (!after.isEmpty()) {
            end=source.indexOf(after,start);
            if (end<0 || source.indexOf(after,end+1)>=0) return Optional.empty();
        }
        return start<end ? Optional.of(source.substring(start,end)) : Optional.empty();
    }
}
