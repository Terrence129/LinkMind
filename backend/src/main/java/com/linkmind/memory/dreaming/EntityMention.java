package com.linkmind.memory.dreaming;

import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.util.DigestUtils;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;

/** A mention is local to one immutable statement. Types and names can change without changing its identity. */
record EntityMention(int mention, UUID id, String label, List<String> kinds, String role, String basis) {
    static List<EntityMention> resolve(String owner, String source, JsonNode record,
                                       List<MemoryOrganizerMapper.Anchor> candidates,
                                       List<EntityMention> existing) {
        return resolve(owner,source,record,candidates,existing,new HashMap<>(),null);
    }

    static List<EntityMention> resolve(String owner,String source,JsonNode record,
                                       List<MemoryOrganizerMapper.Anchor> candidates,
                                       List<EntityMention> existing,Map<String,UUID> subjects,
                                       MemoryOrganizerMapper.SourceGroup origin) {
        var available = new HashMap<String,MemoryOrganizerMapper.Anchor>();
        for (var candidate : candidates) available.put(candidate.id().toString(),candidate);
        // The statement is immutable within a revision. Omission on review is not a retraction.
        var result = new TreeMap<Integer, EntityMention>();
        for (var old : existing) if (old.mention()>0) result.put(old.mention(),old);
        String basis = record.path("basis").asString("note");
        if (!Set.of("direct", "reported", "observed", "inferred").contains(basis)) basis = "note";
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
                // A mention is not a request to mint an ID. A retry of "new" is still the same mention.
                String choice = row.path("id").asString("");
                var prior = result.get(position);
                id = prior==null ? null : prior.id();
                var anchor=available.get(choice);
                if ("defer".equals(choice)) {
                    result.remove(position);
                    continue;
                }
                var labels = new LinkedHashSet<String>();
                labels.add(row.path("kind").asString("").strip());
                for (var value : row.path("kinds")) labels.add(value.asString("").strip());
                labels.removeIf(k -> k.isEmpty() || k.length() > 40 || k.equals("owner") || k.equals("assistant"));
                kinds = List.copyOf(labels);

                // Resolve a selected source before allocating a free-text subject. A namesake,
                // an explicit split or a previous correction must survive a later review.
                boolean proposedGroup = "new".equals(choice) || anchor!=null && anchor.isGroup();
                if (origin!=null && !row.path("namesake").asBoolean(false) &&
                        ("origin".equals(choice) || prior==null && proposedGroup && matchesOrigin(origin,source,name,kinds)))
                    id=origin.entityId();
                else if (anchor!=null && (!anchor.author() || anchor.label().equals(name))) id=anchor.id();
                else if (id==null && "new".equals(choice)) {
                    String key=row.path("key").asString("").strip();
                    id=key.isEmpty() ? UUID.randomUUID() : subjects.computeIfAbsent(key,k->UUID.randomUUID());
                }
                else if (id!=null && "split".equals(choice) && id.toString().equals(row.path("from").asString("")))
                    id=UUID.randomUUID();
                if (id==null) continue;
            }
            result.put(position, new EntityMention(position, id, name, kinds, role, basis));
        }
        return List.copyOf(result.values());
    }

    private static boolean matchesOrigin(MemoryOrganizerMapper.SourceGroup group,String source,String name,List<String> kinds) {
        if (!kinds.contains(group.kind()) || source.indexOf(name)!=source.lastIndexOf(name)) return false;
        String title=StringUtils.trimAllWhitespace(name);
        return !title.isEmpty() && (title.equalsIgnoreCase(StringUtils.trimAllWhitespace(group.label()))
                || title.equalsIgnoreCase(StringUtils.trimAllWhitespace(group.title())));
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
