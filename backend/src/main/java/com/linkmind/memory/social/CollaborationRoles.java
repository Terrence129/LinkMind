package com.linkmind.memory.social;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class CollaborationRoles {
    private final CollaborationRolesMapper mapper;

    public CollaborationRoles(CollaborationRolesMapper mapper) { this.mapper = mapper; }

    public List<Map<String,Object>> actors(String owner,UUID event) {
        var actors = mapper.actors(owner, event);
        actors.forEach(actor -> actor.putIfAbsent("confirmedName", null));
        return actors;
    }

    // A claim cannot change authority. Only a live pair of opposite claims or a unique owner introduction
    // can supply extra private search aliases. Losing either source removes the aliases at query time.
    public void identity(String owner,UUID turn,UUID source,String quote,JsonNode evidence,boolean observed) {
        if (observed) {
            claim(owner,source,quote,evidence.asString("").strip());
            return;
        }
        String first=evidence.path("first").asString("").strip();
        String second=evidence.path("second").asString("").strip();
        if (first.isEmpty() || second.isEmpty() || first.length()>256 || second.length()>256
                || !evidence.path("same").isBoolean() || first.contains(second) || second.contains(first)
                || !quote.contains(first) || !quote.contains(second)) return;
        mapper.introduction(owner,source,turn,quote,first,second,evidence.get("same").asBoolean());
    }

    boolean claim(String owner,UUID source,String quote,String account) {
        return account.length()>=4 && account.length()<=256 && account.indexOf(0)<0
                && containsAccount(quote,account) && mapper.claim(owner,source,quote,account)>0;
    }

    // Do not accept a truncated ID within a longer handle. Interpretation belongs to the model.
    private static boolean containsAccount(String quote,String key) {
        for (int i=quote.indexOf(key);i>=0;i=quote.indexOf(key,i+1)) {
            int end=i+key.length();
            if ((i==0 || !identifierChar(quote.charAt(i-1))) && (end==quote.length() || !identifierChar(quote.charAt(end))))
                return true;
        }
        return false;
    }

    private static boolean identifierChar(char c) {
        return c<128 && (Character.isLetterOrDigit(c) || c=='_' || c=='-');
    }

    public void record(UUID event,JsonNode proposal,JsonNode receipt,List<Map<String,Object>> actors,Map<String,Object> speaker,boolean allActors) {
        UUID item = UUID.fromString(receipt.path("itemId").asString());
        int revision = receipt.path("revision").asInt();
        mapper.recordBasis(item, revision, event, proposal.path("basis").asString());
        JsonNode participants=proposal.path("participants");
        if (!participants.isArray()) return;
        int index=0;
        for (JsonNode part:participants) {
            if (index==64) break;
            String role=part.path("role").asString("").strip();
            String mention=part.path("mention").asString("").strip();
            // A missing annotation must not discard a separately verified source and statement.
            if (role.isEmpty() || role.length()>160 || mention.isEmpty() || mention.length()>256
                    || !proposal.path("quote").asString().contains(mention)) continue;
            String id=part.path("actorId").asString("");
            var match=binding(event,actors,speaker,allActors,mention,id);
            mapper.recordParticipant(item,revision,index++,role,mention,
                    match==null ? null : UUID.fromString(id),
                    match==null ? null : ((Number)match.get("mappingVersion")).longValue());
        }
    }

    private Map<String,Object> binding(UUID event,List<Map<String,Object>> actors,Map<String,Object> speaker,
                                       boolean allActors,String mention,String id) {
        if (id.isEmpty()) return null;
        boolean self=id.equals(speaker.get("actorId"));
        // Missing or contradictory identity evidence leaves the role as text.
        if (!self && !allActors) return null;
        var matches=actors.stream().filter(a->names(a,mention)).toList();
        if (matches.stream().anyMatch(a->!id.equals(a.get("actorId"))) || !self && matches.isEmpty()) return null;
        if (mention.startsWith("@") && (!allActors || !mapper.mentioned(event,UUID.fromString(id),mention))) return null;
        return self ? speaker : matches.getFirst();
    }

    private static boolean names(Map<String,Object> actor,String mention) {
        return mention.equals(actor.get("name")) || mention.equals("@"+actor.get("name")) || mention.equals(actor.get("confirmedName"));
    }
}
