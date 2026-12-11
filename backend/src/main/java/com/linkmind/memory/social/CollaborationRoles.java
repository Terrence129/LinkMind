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

    public void record(UUID event,JsonNode proposal,JsonNode receipt,List<Map<String,Object>> actors,Map<String,Object> speaker,boolean allActors) {
        UUID item = UUID.fromString(receipt.path("itemId").asString());
        int revision = receipt.path("revision").asInt();
        mapper.recordBasis(item, revision, event, proposal.path("basis").asString());
        JsonNode participants=proposal.path("participants");
        if (participants.isMissingNode()) return;
        if (!participants.isArray() || participants.size()>64) throw new IllegalArgumentException("Invalid role list");
        int index=0;
        for (JsonNode part:participants) {
            String role=part.path("role").asString("").strip();
            String mention=part.path("mention").asString("").strip();
            if (role.isEmpty() || role.length()>160 || mention.isEmpty() || mention.length()>256
                    || !proposal.path("quote").asString().contains(mention)) throw new IllegalArgumentException("Invalid participant evidence");
            UUID actor=null;
            Long version=null;
            if (part.hasNonNull("actorId")) {
                String id=part.path("actorId").asString("");
                if (id.equals(speaker.get("actorId"))) {
                    if (!contradictsSpeaker(part,actors,speaker)) {
                        actor=UUID.fromString(id);
                        version=((Number)speaker.get("mappingVersion")).longValue();
                    }
                } else {
                    var match=actors.stream().filter(r -> id.equals(r.get("actorId"))).findFirst();
                    if (match.isEmpty()) throw new IllegalArgumentException("Unknown actor reference");
                    // An incomplete roster cannot prove that a third-party name identifies one person.
                    if (allActors && names(match.get(),mention) && actors.stream().filter(a -> names(a,mention)).count()==1) {
                        actor=UUID.fromString(id);
                        version=((Number)match.get().get("mappingVersion")).longValue();
                    }
                }
            }
            mapper.recordParticipant(item, revision, index++, role, mention, actor, version);
        }
    }

    public static boolean contradictsSpeaker(JsonNode part,List<Map<String,Object>> actors,Map<String,Object> speaker) {
        String id=part.path("actorId").asString("");
        String mention=part.path("mention").asString("");
        return id.equals(speaker.get("actorId")) &&
                actors.stream().anyMatch(a -> !id.equals(a.get("actorId")) && names(a,mention));
    }

    private static boolean names(Map<String,Object> actor,String mention) {
        return mention.equals(actor.get("name")) || mention.equals(actor.get("confirmedName"));
    }
}
