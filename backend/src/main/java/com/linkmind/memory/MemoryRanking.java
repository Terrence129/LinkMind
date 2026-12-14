package com.linkmind.memory;

import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Combines only owner-scoped, independently verified candidates. No model-generated evidence. */
record MemoryRanking(ObjectMapper json, LocalInference inference) {
    private record Candidate(String raw,String body,String topic,String title,boolean lexical) {}

    List<String> select(String query,List<String> lexical,List<MemoryMapper.Neighbor> semantic,int limit) {
        if (lexical.isEmpty() && semantic.isEmpty()) return List.of();
        var fused=new LinkedHashMap<String,Double>();
        var vectorHits=semantic.stream().map(MemoryMapper.Neighbor::receipt).toList();
        for (var ranking:List.of(lexical,vectorHits)) {
            for (int i=0;i<ranking.size();i++) fused.merge(ranking.get(i),1.0/(61+i),Double::sum);
        }
        var pool=fused.keySet().stream().sorted(Comparator.comparingDouble(fused::get).reversed())
                .limit(16).map(raw->{
                    JsonNode value=json.readTree(raw);
                    String body=value.path("statement").asString(value.path("quote").asString(""));
                    var social=value.path("collaboration");
                    if (social.isObject()) {
                        body+=" "+social.path("speaker").asString("")+" "+social.path("confirmedName").asString("")
                                +" "+social.path("matter").asString("");
                        for (var alias:social.path("aliases")) body+=" "+alias.asString();
                    }
                    return new Candidate(raw,body,
                            value.path("topicId").asString(value.path("sourceId").asString("")),value.path("topic").asString(""),lexical.contains(raw));
                }).toList();
        var scores=inference.rank(query,pool.stream().map(c->
                c.title().isBlank() ? c.body() : c.title()+" — "+c.body()).toList());
        var accepted=new LinkedHashMap<Candidate,Double>();
        var topics=new HashSet<String>();
        for (int i=0;i<pool.size();i++) {
            var entry=pool.get(i);
            var match=match(query,entry.body());
            double coverage=match.coverage();
            // Single-token lexical hits include authorized cues and names absent from the statement.
            boolean direct=entry.lexical() && (coverage>=0.45 || query.codePointCount(0,query.length())<=4
                    || query.chars().allMatch(c->c<128 && !Character.isWhitespace(c)));
            // A clear semantic winner can recover a paraphrase with no common words.
            // With no calibrated cross-encoder result fall back to lexical evidence only.
            boolean strongNeighbor=!semantic.isEmpty() && vectorHits.getFirst().equals(entry.raw())
                    && semantic.getFirst().similarity()>=0.86 && (coverage==0 || match.spans()>1);
            boolean relevant=scores!=null && (scores[i]>=-2.0 || strongNeighbor && scores[i]>=-6.0);
            if (direct || relevant || entry.lexical() && (match.spans()>1 || match.distinctPairs()>=4) && coverage>=0.32) {
                double score=scores==null ? 0 : scores[i];
                accepted.put(entry,score+coverage+fused.get(entry.raw())*60);
                if (!entry.topic().isEmpty()) topics.add(entry.topic());
            }
        }
        // Preserve complementary evidence, but a weak sibling cannot independently open a topic.
        for (var entry:pool) if (entry.lexical() && topics.contains(entry.topic()))
            accepted.putIfAbsent(entry,Double.NEGATIVE_INFINITY);
        return accepted.entrySet().stream().sorted(Map.Entry.<Candidate,Double>comparingByValue().reversed())
                .limit(limit).map(e->e.getKey().raw()).toList();
    }

    private record Match(double coverage,int spans,int distinctPairs) {}

    private static Match match(String query,String text) {
        String q=query.toLowerCase(Locale.ROOT).strip(), body=text.toLowerCase(Locale.ROOT);
        if (body.contains(q)) return new Match(1,1,0);
        var parts=new HashSet<String>();
        int[] chars=q.codePoints().toArray();
        boolean previous=false;
        int spans=0;
        for (int i=1;i<chars.length;i++) {
            if (!Character.isLetterOrDigit(chars[i-1]) || !Character.isLetterOrDigit(chars[i])) {
                previous=false;
                continue;
            }
            String part=new String(chars,i-1,2);
            boolean hit=body.contains(part);
            if (parts.add(part) && hit && !previous) spans++;
            previous=hit;
        }
        int matched=(int)parts.stream().filter(body::contains).count();
        return new Match(parts.isEmpty() ? 0 : (double)matched/parts.size(),spans,matched);
    }
}
