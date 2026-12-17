package com.linkmind.connector.catalog;

import com.linkmind.connector.Connections.View;
import java.util.*;

import static com.linkmind.connector.catalog.ConnectorDirectory.clip;

/** Port of Hermes tools/tool_search_catalog.py, scoped to the current grants. See CONNECTOR_NOTICES.md. */
final class ToolSearch {
    record Entry(int index,String name,String text,Map<String,Integer> terms) {}
    record Hit(View view,int index,double score,boolean nominate) {}

    // Adjacent Han pairs preserve word order without a segmentation dictionary.
    private static List<String> terms(String text) {
        var result=new ArrayList<String>();
        var word=new StringBuilder();
        int previous=-1;
        for (int i=0;i<text.length();) {
            int c=text.codePointAt(i);
            i+=Character.charCount(c);
            boolean han=Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN;
            if (!han && Character.isLetterOrDigit(c)) word.appendCodePoint(Character.toLowerCase(c));
            else if (!word.isEmpty()) {
                result.add(word.toString());
                word.setLength(0);
            }
            if (han && previous>=0) result.add(new String(new int[]{previous,c},0,2));
            previous=han?c:-1;
        }
        if (!word.isEmpty()) result.add(word.toString());
        return result;
    }

    static List<Entry> index(View view) { return index(view,null); }

    static List<Entry> index(View view,AppCatalog catalog) {
        var allowed=new HashSet<>(view.allowed());
        var entries=new ArrayList<Entry>();
        var source=terms(view.name()+" "+view.account());
        for (int i=0;i<view.tools().size();i++) {
            var tool=view.tools().get(i);
            if (!allowed.contains(tool.name())) continue;
            var name=tool.name().toLowerCase(Locale.ROOT);
            String description=catalog==null?tool.description():catalog.description(view.serviceId(),tool.name(),tool.description());
            var text=clip(description,1000).toLowerCase(Locale.ROOT);
            var weights=new HashMap<String,Integer>();
            for (var field:tool.inputSchema().path("properties").properties()) {
                if (weights.size()>128) break;
                String note=catalog==null?"":catalog.parameterNote(view.serviceId(),field.getKey(),field.getValue());
                String hint=note.isEmpty()?field.getValue().path("description").asString(""):note;
                for (var t:terms(clip(field.getKey(),80)+" "+clip(hint,80))) weights.put(t,1);
            }
            for (var t:source) weights.put(t,1);
            // An operation's opening description usually states its purpose. Long notes,
            // repeated caveats and examples should not outweigh it.
            for (var t:terms(text)) weights.put(t,1);
            for (var t:terms(clip(text,60))) weights.put(t,2);
            for (var t:terms(name)) weights.merge(t,4,Integer::sum);
            entries.add(new Entry(i,name,text,weights));
        }
        return List.copyOf(entries);
    }

    static List<Hit> rank(String query,Map<View,List<Entry>> sources) {
        return rank(query,sources,"");
    }

    static List<Hit> rank(String query,Map<View,List<Entry>> sources,String request) {
        String excerpt=clip(request,240);
        var context=new HashSet<>(terms(excerpt));
        context.removeIf(t->t.codePoints().noneMatch(Character::isLetter));
        int[] characters=excerpt.codePoints().filter(c->Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN)
                .distinct().limit(48).toArray();
        var terms=new LinkedHashSet<>(terms(query));
        // Dates and resource numbers are often rarer than the operation itself. Preserve exact identifiers
        // below but do not let a stray year nominate unrelated functions in a natural-language search.
        if (terms.stream().anyMatch(t->t.codePoints().anyMatch(Character::isLetter)))
            terms.removeIf(t->t.codePoints().allMatch(Character::isDigit));
        var frequencies=new HashMap<String,Integer>();
        var direct=new HashSet<String>();
        int count=0;
        long length=0;
        for (var entries:sources.values()) for (var e:entries) {
            count++;
            length+=e.terms.size();
            for (String term:terms) {
                int tf=e.terms.getOrDefault(term,0);
                if (tf>0) frequencies.merge(term,1,Integer::sum);
                if (tf>1) direct.add(term);
            }
        }
        double average=Math.max(1,(double)length/Math.max(count,1));
        var weights=new HashMap<String,Double>();
        for (var f:frequencies.entrySet()) weights.put(f.getKey(),Math.log((count+1.0)/(f.getValue()+0.5)));
        // Hermes relevance floor over action names and descriptions. Account names and
        // parameter examples help ranking but cannot nominate an operation by themselves.
        String gate=terms.stream().filter(direct::contains).min(Comparator.comparingInt(frequencies::get)).orElse("");
        int required=direct.size()<4?1:(direct.size()+1)/2;
        // Single characters refine a matching source. Only direct terms can nominate a schema.
        int[] han=query.codePoints().filter(c->Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN).distinct().toArray();
        var hits=new ArrayList<Hit>();
        var named=sources.keySet().stream().filter(v->!v.account().isBlank() && excerpt.contains(v.account()))
                .limit(2).toList();
        for (var source:sources.entrySet()) {
            var view=source.getKey();
            String label=(view.name()+" "+view.account()).toLowerCase(Locale.ROOT);
            boolean scoped=label.contains(query);
            boolean accountMatch=named.size()==1 && named.getFirst()==view;
            var rarity=new HashMap<Integer,Double>();
            // A word rare across the catalog may be boilerplate within this account.
            if (accountMatch && source.getValue().stream().anyMatch(e->!Collections.disjoint(terms,e.terms.keySet()))) {
                for (int c:characters) {
                    int n=0;
                    for (var e:source.getValue()) if (e.text.indexOf(c)>=0) n++;
                    if (n>0) rarity.put(c,Math.log((source.getValue().size()+1.0)/n));
                }
            }
            for (var e:source.getValue()) {
                boolean exact=e.name.equals(query);
                boolean partial=e.name.contains(query) || e.text.contains(query);
                double score=0;
                int matched=0;
                double norm=1.2*(0.5+0.5*e.terms.size()/average);
                for (var w:weights.entrySet()) {
                    var tf=e.terms.get(w.getKey());
                    if (tf==null) continue;
                    if (tf>1) matched++;
                    score+=w.getValue()*(tf==1?0.5:tf*2.2/(tf+norm));
                }
                if (score>0 && han.length>0) {
                    int common=0;
                    for (int c:han) if (e.text.indexOf(c)>=0) common++;
                    score+=6.0*common/han.length;
                }
                if (exact) score=Double.MAX_VALUE;
                else if (partial) score+=8;
                if (scoped) score+=6;
                // Within a matching account, recover fields omitted by a paraphrased search.
                // Context terms cannot nominate a schema or resolve account ambiguity.
                if ((score>0 || !rarity.isEmpty()) && !exact && !context.isEmpty()) {
                    int shared=0;
                    for (var term:context) if (e.terms.getOrDefault(term,0)>1) shared++;
                    double common=0;
                    for (int c:characters) if (e.text.indexOf(c)>=0) common+=rarity.getOrDefault(c,1.0);
                    if (score>0 || shared>0 || common>=1.5)
                        score+=!rarity.isEmpty()?10+Math.min(40,common*4):Math.min(15,shared*4+common*1.5);
                }
                // Keep weaker summaries searchable across languages. Apply the floor to schema loading only.
                boolean nominate=exact || e.terms.getOrDefault(gate,0)>1 && matched>=required;
                if (score>0) hits.add(new Hit(view,e.index,score,nominate));
            }
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed()
                .thenComparing(h->h.view.name()).thenComparing(h->h.view.account())
                .thenComparing(h->h.view.tools().get(h.index).name()));
        // Offer at most one prerequisite after the best direct match. It grants no extra authority.
        if (!hits.isEmpty()) {
            var first=hits.getFirst();
            var fields=first.view.tools().get(first.index).inputSchema().path("required");
            for (var field:fields) {
                String id=field.asString("").toLowerCase(Locale.ROOT);
                if (id.length()<3) continue;
                for (var e:sources.get(first.view)) {
                    var t=first.view.tools().get(e.index);
                    if (e.index==first.index || !t.readOnly() || t.destructive() || !t.inputSchema().path("required").isEmpty()) continue;
                    if (e.terms.getOrDefault(id,0)>1) {
                        hits.removeIf(h->h.view==first.view && h.index==e.index);
                        hits.add(1,new Hit(first.view,e.index,0,false));
                        return hits;
                    }
                }
            }
        }
        return hits;
    }
}
