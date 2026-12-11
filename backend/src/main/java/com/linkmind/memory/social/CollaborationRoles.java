package com.linkmind.memory.social;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class CollaborationRoles {
    private final NamedParameterJdbcTemplate db;

    public CollaborationRoles(NamedParameterJdbcTemplate db) { this.db=db; }

    public List<Map<String,Object>> actors(String owner,UUID event) {
        return db.queryForList("""
                SELECT DISTINCT a.actor_id::text AS "actorId",a.source_name AS "name",a.person_name AS "confirmedName",
                       a.application,v.mapping_version AS "mappingVersion"
                FROM memory_social_context src JOIN memory_social_context a ON a.owner_id=src.owner_id AND a.matter_id=src.matter_id
                JOIN memory_social_actor v ON v.id=a.actor_id
                WHERE src.owner_id=:owner AND src.source_id=:event
                  AND EXISTS(SELECT FROM memory_fragment f WHERE f.source_id=a.source_id)
                ORDER BY 1 LIMIT 65
                """,Map.of("owner",owner,"event",event));
    }

    public void record(UUID event,JsonNode proposal,JsonNode receipt,List<Map<String,Object>> actors,Map<String,Object> speaker,boolean allActors) {
        var key=new MapSqlParameterSource("item",UUID.fromString(receipt.path("itemId").asString()))
                .addValue("revision",receipt.path("revision").asInt()).addValue("source",event)
                .addValue("basis",proposal.path("basis").asString());
        db.update("""
                UPDATE memory_revision SET basis_source_id=:source,collaboration_basis=:basis
                WHERE item_id=:item AND revision=:revision AND basis_source_id IS NULL
                """,key);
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
            key.addValue("position",index++).addValue("role",role).addValue("mention",mention)
                    .addValue("actor",actor).addValue("mapping",version);
            db.update("""
                    INSERT INTO memory_social_participant(item_id,revision,position,role,mention,actor_id,mapping_version)
                    VALUES(:item,:revision,:position,:role,:mention,:actor,:mapping) ON CONFLICT DO NOTHING
                    """,key);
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
