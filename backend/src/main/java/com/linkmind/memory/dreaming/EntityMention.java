package com.linkmind.memory.dreaming;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.util.DigestUtils;
import tools.jackson.databind.JsonNode;

/** A mention is local to one immutable statement. Types and names can change without changing its identity. */
record EntityMention(int mention, UUID id, String label, List<String> kinds, String role, String basis) {
    static List<EntityMention> resolve(String owner, String source, JsonNode record, JsonNode matches,
                                       List<MemoryOrganizerMapper.Anchor> candidates,
                                       List<MemoryOrganizerMapper.Existing> existing) {
        var ids = new HashMap<Integer, UUID>();
        for (var old : existing) ids.put(old.mention(), old.id());
        for (var match : matches) {
            int position = position(source, match);
            if (position <= 0) continue;
            var selected = match.path("id").asString("");
            if (selected.equals("new")) ids.remove(position);
            else for (var candidate : candidates)
                if (candidate.id().toString().equals(selected)) ids.put(position, candidate.id());
        }
        String basis = record.path("basis").asString("note");
        if (!Set.of("direct", "reported", "observed", "inferred").contains(basis)) basis = "note";
        var result = new TreeMap<Integer, EntityMention>();
        for (var row : record.path("entities")) {
            String name = row.path("name").asString("").strip();
            String role = row.path("role").asString("").strip();
            if (role.length() > 80) role = "";
            String self = row.path("self").asString("");
            int position;
            UUID id;
            List<String> kinds;
            if (self.equals("owner") || self.equals("assistant")) {
                position = self.equals("owner") ? -1 : -2;
                name = position == -1 ? "本人" : "助手";
                // Preserve the two workspace IDs used by the trusted account projection since V107.
                String hash = DigestUtils.md5DigestAsHex((owner + "/" + self).getBytes(StandardCharsets.UTF_8));
                id = new UUID(Long.parseUnsignedLong(hash.substring(0,16),16), Long.parseUnsignedLong(hash.substring(16),16));
                kinds = List.of(self);
            } else {
                position = position(source, row);
                if (position <= 0) continue;
                id = ids.computeIfAbsent(position, ignored -> UUID.randomUUID());
                var labels = new LinkedHashSet<String>();
                labels.add(row.path("kind").asString("").strip());
                for (var value : row.path("kinds")) labels.add(value.asString("").strip());
                labels.removeIf(k -> k.isEmpty() || k.length() > 40 || k.equals("owner") || k.equals("assistant"));
                kinds = List.copyOf(labels);
            }
            result.put(position, new EntityMention(position, id, name, kinds, role, basis));
        }
        return List.copyOf(result.values());
    }

    private static int position(String source, JsonNode row) {
        String name = row.path("name").asString("").strip();
        int occurrence = row.path("occurrence").asInt(1);
        if (name.isEmpty() || name.length() > 100 || occurrence < 1) return 0;
        int start = -name.length();
        for (int i = 0; i < occurrence; i++) {
            start = source.indexOf(name, start + name.length());
            if (start < 0) return 0;
        }
        return source.codePointCount(0, start) + 1;
    }
}
