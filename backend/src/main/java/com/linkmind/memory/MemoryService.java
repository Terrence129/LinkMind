package com.linkmind.memory;

import com.linkmind.Sha256;
import com.linkmind.channel.ChannelEndpoint;
import java.text.BreakIterator;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Storage, provenance and visibility. Natural-language relationships and proposals belong to the model. */
@Service
public class MemoryService {
    private static final int DIRECTORY_PAGE_SIZE=48;
    private final MemoryMapper db;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private List<ChannelEndpoint> channels=List.of();
    private final ObjectMapper json;

    private final ZoneId zone;
    private LocalInference inference;
    private MemoryRanking ranking;

    @org.springframework.beans.factory.annotation.Autowired
    void configureModels(@Value("${linkmind.memory.models:}") String path) {
        inference=new LocalInference(json,path);
        ranking=new MemoryRanking(json,inference);
    }

    @jakarta.annotation.PreDestroy
    void closeInference() { inference.close(); }

    public boolean localModelsInstalled() { return inference.installed(); }

    public String embedStatement(String statement) { return inference.vector("passage: "+statement); }

    public List<String> neighbors(String owner,String vector) {
        if (vector==null) return List.of();
        var now=OffsetDateTime.now(zone);
        return db.semantic(owner,vector,now,now.plusNanos(1000),null,null).stream()
                .map(row->json.readTree(row.receipt()).path("itemId").asString()).toList();
    }

    @Value("${linkmind.memory.published-only:false}")
    private boolean publishedOnly;

    public MemoryService(MemoryMapper db, ObjectMapper json,
                         @Value("${linkmind.memory.time-zone:}") String configuredZone) {
        this.db = db;
        this.json = json;
        configureModels("");
        this.zone = configuredZone.isBlank() ? ZoneId.systemDefault() : ZoneId.of(configuredZone);
    }

    /** Preserve exposure for withdrawal separately from explicitly cited premises. */
    public void recordReviewOrigins(String owner, UUID contextTurn, JsonNode proposal, JsonNode receipt, List<Map<String,Object>> revisions,
                                    List<Map<String,Object>> cited) {
        UUID item=uuid(receipt,"itemId");
        int revision=integer(receipt,"revision");
        if (contextTurn!=null && !proposal.path("quote").asString("").contains(proposal.path("statement").asString("")))
            db.recordAnalysisTurnOrigins(owner,contextTurn,item,revision);
        if (!revisions.isEmpty()) db.recordRevisionOrigins(owner,item,revision,json.writeValueAsString(revisions));
        for(var ref:cited) db.registerReference(owner,UUID.fromString(ref.get("sourceId").toString()),
                ref.get("sourceVersion").toString(),ref.get("quote").toString());
        if (!cited.isEmpty()) db.recordReviewPassages(item,revision,json.writeValueAsString(cited));
    }

    @Value("${linkmind.memory.background-bytes:1800}")
    private int backgroundBytes = 1800;

    public PersonalContext background(String owner) {
        if (backgroundBytes <= 0) return PersonalContext.EMPTY;
        return PersonalContext.select(db.background(owner), Math.min(6000,backgroundBytes), json);
    }

    /** How the owner talks, under a fixed budget. Shared audiences get only revisions the owner approved. */
    public PersonalContext voice(String owner, boolean shared) {
        return PersonalContext.select(db.voice(owner, shared), 400, json);
    }

    @Transactional
    public boolean approveVoice(String owner, UUID item, int revision, boolean approved) {
        return db.approveVoice(owner, item, revision, approved) == 1;
    }

    public boolean hasApplicablePrivateMemory(String owner) { return db.hasApplicablePrivateMemory(owner); }

    public long version(String owner) { return db.version(owner); }

    @Transactional
    public long lockVersion(String owner) {
        db.ensureOwner(owner);
        return db.lockOwner(owner);
    }

    public List<Map<String,Object>> previousEpisode(String owner,UUID turn) {
        return maps(db.previousEpisode(owner,turn));
    }

    public List<Map<String,Object>> sources(String owner, UUID turnId) {
        var rows=maps(db.sources(owner,turnId));
        for (var row : rows) {
            var occurred=OffsetDateTime.parse(row.get("occurredAt").toString()).atZoneSameInstant(zone);
            row.put("occurredAt",occurred.toOffsetDateTime().toString());
            row.put("timeZone",zone.getId());
        }
        return rows;
    }

    public String sourceClock(String owner, UUID turn, List<UUID> ids) {
        var now = java.time.ZonedDateTime.now(zone);
        var sources = maps(db.sourceTimes(owner,turn,json.writeValueAsString(ids)));
        for (var source : sources) {
            var instant = OffsetDateTime.parse(source.get("occurredAt").toString());
            source.put("occurredAt", instant.atZoneSameInstant(zone).toOffsetDateTime().toString());
        }
        return "Today " + now.toLocalDate() + " in " + zone.getId()
                + ". Resolve relative dates at each message time. User sources " + json.writeValueAsString(sources);
    }

    public List<Map<String,Object>> related(String owner, String query) {
        var now=OffsetDateTime.now(ZoneOffset.UTC);
        var period=new Period(now,now.plusNanos(1000));
        return maps(db.revisions(owner, null, terms(query), period.from(), period.until(), false,null,null));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String,Object>> maps(List<String> rows) {
        return rows.stream().map(value -> (Map<String,Object>)json.readValue(value, Map.class)).toList();
    }

    /** A citation can span retrieval units, but every non-whitespace character must have
     * actually occurred in the authorized review window delivered to this model. */
    public Map<String,Object> reviewedReference(String owner,List<Map<String,Object>> window,String source,String quote) {
        if(quote.isBlank() || quote.length()>4000) return null;
        var passages=window.stream().filter(row->source.equals(row.get("sourceId").toString())).toList();
        if(passages.isEmpty()) return null;
        var version=passages.getFirst().get("sourceVersion").toString();
        Integer start=db.referenceStart(owner,UUID.fromString(source),version,quote);
        if(start==null) return null;
        int[] characters=quote.codePoints().toArray();
        boolean[] covered=new boolean[characters.length];
        for(var passage:passages) {
            int from=((Number)passage.get("startOffset")).intValue()-start;
            int[] part=passage.get("quote").toString().codePoints().toArray();
            for(int j=Math.max(0,-from);j<part.length && j+from<characters.length;j++)
                if(part[j]==characters[j+from]) covered[j+from]=true;
        }
        for(int i=0;i<characters.length;i++) if(!covered[i] && !Character.isWhitespace(characters[i])) return null;
        return Map.of("sourceId",source,"sourceVersion",version,"quote",quote,"startOffset",start,
                "endOffset",start+characters.length);
    }

    /** Resolve only the authorized fields. An incomplete selection cannot become a draft. */
    @Transactional(readOnly = true)
    public List<String> disclosed(String owner, UUID audience, List<UUID> itemIds, LocalDate targetDate) {
        if (audience == null || !db.audience(owner,audience) || itemIds == null || itemIds.size()>32) return List.of();
        var start = targetDate.atStartOfDay(zone).toOffsetDateTime();
        var out = new LinkedHashSet<String>();
        for (UUID item : itemIds) {
            if (item == null) return List.of();
            var found = db.shared(owner,audience,"draft",item,"[]",start,targetDate.plusDays(1).atStartOfDay(zone).toOffsetDateTime());
            if (found.isEmpty()) return List.of();
            for (String row : found) out.add(json.readTree(row).path("statement").asString());
        }
        return List.copyOf(out);
    }

    @Transactional
    public JsonNode execute(String owner, UUID conversationId, UUID turnId, UUID operationId, String tool, JsonNode args) {
        return execute(owner,conversationId,turnId,operationId,tool,args,() -> true);
    }

    @Transactional
    public JsonNode execute(String owner, UUID conversationId, UUID turnId, UUID operationId, String tool, JsonNode args,
                            java.util.function.BooleanSupplier mayRetry) {
        if (owner == null || args == null || !args.isObject() || operationId == null) return status("INVALID");
        String entry = db.entry(owner, conversationId, turnId);
        if (entry == null) return status("NOT_AVAILABLE");
        try {
            boolean lookup=Set.of("memory_search","memory_get").contains(tool);
            if ("WORKER".equals(entry) && lookup) {
                UUID audience=db.workerAudience(conversationId);
                return audience==null ? status("NOT_AVAILABLE") : read(owner,audience,turnId,tool,args,mayRetry);
            }
            if (!Set.of("MAIN","CHAT").contains(entry)) return status("NOT_AVAILABLE");
            if (lookup) {
                var result=read(owner,null,turnId,tool,args,mayRetry);
                if (!args.hasNonNull("targetPeriod") && "SUCCEEDED".equals(result.path("status").asString())) {
                    attachEntities(owner,result);
                    if (!result.has("profiles")) attachProfiles(owner,(ObjectNode)result,args);
                    describePlatforms((ObjectNode)result,false);
                }
                return result;
            }
            if ("memory_list".equals(tool)) return list(owner,
                    args.hasNonNull("afterItemId") ? uuid(args,"afterItemId") : null,
                    args.hasNonNull("topicId") ? uuid(args,"topicId") : null,
                    args.hasNonNull("entityId") ? uuid(args,"entityId") : null,null);
            if ("memory_list_grants".equals(tool)) {
                var item=args.hasNonNull("itemId") ? uuid(args,"itemId") : null;
                var reader=args.hasNonNull("audienceId") ? uuid(args,"audienceId") : null;
                var after=args.hasNonNull("afterGrantId") ? uuid(args,"afterGrantId") : null;
                var rows=db.grants(owner,item,reader,after);
                var result=status("SUCCEEDED");
                add(result,"grants",rows.stream().limit(50).toList());
                if (rows.size()>50) result.put("nextAfterGrantId",result.path("grants").get(49).path("grantId").asString());
                return result;
            }
            return change(owner,turnId,operationId,tool,args,false);
        } catch (InvalidArgument invalid) {
            return status("INVALID").put("instruction",invalid.getMessage());
        } catch (DateTimeException invalid) {
            return status("INVALID").put("instruction","Use ISO dates or timestamps.");
        }
    }

    /** Only the channel review can supply an event as the evidence boundary. */
    @Transactional
    public JsonNode executeObserved(String owner, UUID eventId, UUID operationId,String tool,JsonNode args) {
        if (operationId==null || eventId==null || args==null || !args.isObject()) return status("INVALID");
        if (!Set.of("memory_save","memory_revise","memory_support").contains(tool)) return status("NOT_AVAILABLE");
        return change(owner,eventId,operationId,tool,args,true);
    }

    private JsonNode change(String owner,UUID turnId,UUID operationId,String tool,JsonNode args,boolean observed) {
        try {
            lockVersion(owner);
            UUID matter=observed ? db.sourceMatter(owner,turnId) : null;
            if (observed && (matter==null || !turnId.equals(uuid(args,"sourceId"))
                    || !"memory_save".equals(tool) && !matter.equals(db.itemMatter(owner,uuid(args,"itemId")))))
                return status("NOT_AVAILABLE");
            String fingerprint = fingerprint(tool, args);
            var receipt = db.receipt(owner,operationId);
            if (receipt != null) {
                if (!receipt.fingerprint().equals(fingerprint)) return status("CONFLICT");
                var result = json.readTree(receipt.result());
                if (result.has("revision") && (!db.usableReceiptRevision(owner,uuid(result,"itemId"),integer(result,"revision"))
                        || evidence(owner,turnId,args)==null)) return status("NOT_AVAILABLE");
                if ("memory_grant".equals(tool) && (!db.activeGrant(owner,uuid(result,"grantId"))
                        || !db.audience(owner,uuid(args,"audienceId")))) return status("NOT_AVAILABLE");
                return result;
            }
            if (observed && !"memory_save".equals(tool)
                    && !db.actorCanUpdate(turnId,uuid(args,"itemId"),integer(args,"expectedRevision")))
                return status("NOT_AVAILABLE");
            ObjectNode result = switch (tool) {
                case "memory_save", "memory_revise" -> write(owner,turnId,tool,args);
                case "memory_support" -> support(owner,turnId,args);
                case "memory_forget" -> forget(owner,turnId,args);
                case "memory_revoke_source" -> db.revokeSource(owner,uuid(args,"sourceId"),operationId) == 1
                        ? status("SUCCEEDED").put("sourceId",args.path("sourceId").asString()) : status("NOT_AVAILABLE");
                case "memory_grant", "memory_revoke" -> grant(owner,turnId,tool,args);
                default -> status("INVALID");
            };
            if ("SUCCEEDED".equals(result.path("status").asString())) {
                if (observed && "memory_save".equals(tool)) db.socialItem(owner,uuid(result,"itemId"),matter);
                db.changed(owner);
                db.saveReceipt(owner,operationId,fingerprint,result.toString());
            }
            return result;
        } catch (InvalidArgument invalid) {
            return status("INVALID").put("instruction",invalid.getMessage());
        } catch (DateTimeException invalid) {
            return status("INVALID").put("instruction","Use ISO dates or timestamps. Use JSON null for unspecified dates.");
        }
    }

    private void attachProfiles(String owner,ObjectNode page,JsonNode args) {
        var ids=new LinkedHashSet<String>();
        for (var row:page.path("history")) {
            var source=row.path("collaboration");
            for (String field:List.of("personId","actorId"))
                if (source.hasNonNull(field)) ids.add(source.get(field).asString());
        }
        for (var row:page.path("revisions")) for (var ref:row.path("entities"))
            if (ref.hasNonNull("id")) ids.add(ref.get("id").asString());
        String name=args.path("namedSubject").asString("").strip();
        String query=args.path("query").asString("").strip();
        if (ids.isEmpty() && name.isEmpty() && query.isEmpty()) return;
        var profiles=db.linked(owner,name,query,json.writeValueAsString(ids));
        if (!profiles.isEmpty()) add(page,"profiles",profiles);
    }

    // Descriptors are local protocol metadata. Do not open a session or load a roster for recall.
    private void describePlatforms(ObjectNode page,boolean settings) {
        var used=new LinkedHashSet<String>();
        if (!settings) {
            for (var profile:page.path("profiles")) for (var account:profile.path("accounts"))
                used.add(account.path("application").asString());
            if (used.isEmpty()) return;
        }
        var platforms=json.createObjectNode();
        for (var channel:channels) if (settings || used.contains(channel.application())) {
            platforms.putObject(channel.application()).put("label",channel.label()).put("idType",channel.accountIdType());
        }
        if (!platforms.isEmpty()) page.set("platforms",platforms);
    }

    public JsonNode settings(String owner,String view,UUID after,UUID cursor,String filter) {
        var result=json.createObjectNode();
        switch (view) {
            case "notes" -> {
                result=list(owner,after,null,null,0);
                if (after==null) {
                    result.set("background",json.valueToTree(background(owner).facts()));
                    var approved=db.voice(owner,true);
                    var voice=result.putArray("voice");
                    for (var f:db.voice(owner,false)) voice.addObject().put("itemId",f.itemId().toString())
                            .put("revision",f.revision()).put("statement",f.statement()).put("approved",approved.contains(f));
                }
            }
            case "catalog" -> directory(owner,result,cursor,filter,null);
            case "identities" -> add(result,"profiles",db.linked(owner,null,null,"[]"));
            default -> throw new IllegalArgumentException("Unknown memory view");
        }
        describePlatforms(result,true);
        return result;
    }

    private void directory(String owner,ObjectNode page,UUID cursor,String filter,UUID topic) {
        var ids=db.directory(owner,cursor,filter.strip(),DIRECTORY_PAGE_SIZE+1);
        if (ids.size()>DIRECTORY_PAGE_SIZE) page.put("nextDirectory",ids.get(DIRECTORY_PAGE_SIZE-1).toString());
        String items=json.writeValueAsString(ids.stream().limit(DIRECTORY_PAGE_SIZE).toList());
        add(page,"profiles",db.profiles(owner,items));
        add(page,"topics",db.topicIndex(owner,items,topic));
        if (cursor==null && topic==null) {
            var profiles=(ArrayNode)page.get("profiles");
            var seen=new LinkedHashSet<String>();
            for (var profile:profiles) seen.add(profile.get("id").asString());
            for (String raw:db.linked(owner,null,null,"[]")) {
                var profile=json.readTree(raw);
                if (seen.add(profile.get("id").asString()) && matches(profile,filter.strip())) profiles.add(profile);
            }
        }
    }

    private static boolean matches(JsonNode profile,String filter) {
        String term=filter.toLowerCase(java.util.Locale.ROOT);
        if (profile.path("name").asString().toLowerCase(java.util.Locale.ROOT).contains(term)) return true;
        for (var account:profile.path("accounts")) for (String key:List.of("name","id","application"))
            if (account.path(key).asString("").toLowerCase(java.util.Locale.ROOT).contains(term)) return true;
        return false;
    }

    public boolean published(String owner,UUID item,int revision) {
        return db.usableReceiptRevision(owner,item,revision);
    }

    private void attachEntities(String owner, JsonNode page) {
        var ids=new java.util.ArrayList<String>();
        for (var row:page.path("revisions")) if (row.hasNonNull("itemId")) ids.add(row.get("itemId").asString());
        if (ids.isEmpty()) return;
        for (String raw:db.memberships(owner,json.writeValueAsString(ids))) {
            var ref=json.readTree(raw);
            for (var row:page.path("revisions"))
                if (ref.path("item").equals(row.path("itemId")) && ref.path("revision").asInt()==row.path("revision").asInt())
                    ((ObjectNode)row).set("entities",ref.get("entities"));
        }
    }

    public JsonNode overview(String owner,UUID after,UUID topic,int offset) {
        return overview(owner,after,topic,null,offset);
    }

    public JsonNode overview(String owner,UUID after,UUID topic,UUID entity,int offset) {
        return overview(owner,after,topic,entity,offset,null,"");
    }

    public JsonNode overview(String owner,UUID after,UUID topic,UUID entity,int offset,UUID cursor,String filter) {
        var page=list(owner,after,topic,entity,Math.max(0,offset));
        if (entity!=null) page.putArray("topics");
        else directory(owner,page,cursor,filter,topic);
        if (page.get("experiences") instanceof ArrayNode events) {
            page.put("moreExperiences",events.size()>50);
            if (events.size()>50) events.remove(50);
        }
        describePlatforms(page,true);
        page.set("background",json.valueToTree(background(owner).facts()));
        return page;
    }

    private ObjectNode list(String owner,UUID after,UUID topic,UUID entity,Integer offset) {
        if (entity!=null && topic!=null) return status("INVALID");
        var result=(ObjectNode)json.readTree(db.page(owner,after,OffsetDateTime.now(zone),topic,entity,offset));
        result.put("status","SUCCEEDED");
        var rows=(ArrayNode)result.get("revisions");
        if (rows.size()>12) {
            rows.remove(12);
            result.put("nextAfterItemId",rows.get(11).path("itemId").asString());
        }
        attachEntities(owner,result);
        if (offset==null) {
            if (entity==null) attachProfiles(owner,result,json.createObjectNode());
            describePlatforms(result,false);
        }
        return result;
    }

    private Period period(JsonNode target) {
        var from=date(target,"from",OffsetDateTime.now(zone));
        var nextDay=from.atZoneSameInstant(zone).plusDays(1).toOffsetDateTime();
        var until=date(target,"until",target.hasNonNull("from") ? nextDay : from.plusSeconds(1));
        if (!until.isAfter(from)) throw new InvalidArgument("The end of the requested interval must be after its start.");
        return new Period(from,until);
    }

    public JsonNode readForGroup(String owner, UUID audience, UUID turn, String tool, JsonNode args,
                                 java.util.function.BooleanSupplier mayRetry) {
        if (!Set.of("memory_search", "memory_get").contains(tool)
                || !"group_reply".equals(db.resourcePurpose(owner, audience))) return status("NOT_AVAILABLE");
        try {
            return read(owner, audience, turn, tool, args, mayRetry);
        } catch (InvalidArgument invalid) {
            return status("INVALID").put("instruction", invalid.getMessage());
        } catch (DateTimeException invalid) {
            return status("INVALID").put("instruction", "Use ISO dates or timestamps.");
        }
    }

    /** The verified channel adapter binds the audience to its feed before invoking this read. */
    public List<String> groupFields(String owner, UUID feed, String query, UUID item) {
        return db.shared(owner,feed,"group_reply",item,query.isBlank() ? "[]" : terms(query),
                OffsetDateTime.now(zone),OffsetDateTime.now(zone).plusSeconds(1));
    }

    public OffsetDateTime draftExpiry(String owner, UUID audience, List<UUID> items) {
        return db.draftExpiry(owner,audience,json.writeValueAsString(items));
    }

    private JsonNode read(String owner, UUID audience, UUID turn, String tool, JsonNode args, java.util.function.BooleanSupplier mayRetry) {
        boolean byId = tool.equals("memory_get");
        UUID item = args.hasNonNull("itemId") ? uuid(args,"itemId") : null;
        String selector = args.path("kind").asString("");
        if (!Set.of("","all","revisions","history").contains(selector)) return status("INVALID");
        if (byId && item==null && !args.hasNonNull("sourceId"))
            return status("INVALID").put("instruction","Use itemId for a fact, or memory_list for an entityId or topicId.");
        if (!byId && args.hasNonNull("subject") && !Set.of("owner","other","everyone").contains(args.path("subject").asString("")))
            return status("INVALID").put("instruction","Use owner, other, everyone, or null for the personal default.");
        if (audience==null && item!=null) item=db.mergedItem(owner,item);
        String keywords = byId ? "[]" : terms(text(args,"query",500));
        if (!byId && keywords.equals("[]")) return status("INVALID");
        JsonNode target = args.path("targetPeriod");
        var range=period(target);
        String named=audience==null && !byId && args.hasNonNull("namedSubject") ? text(args,"namedSubject",200) : null;
        if (named!=null && !db.userNamedSubject(owner,turn,named)) {
            var previous=args.hasNonNull("targetPeriod") ? List.<String>of() : db.previousProfiles(owner,turn,named);
            if (previous.isEmpty()) return status("INVALID").put("instruction","Use a name quoted from the current user request, or null.");
            var identity=status("SUCCEEDED").put("searchedSubject","identity");
            add(identity,"profiles",previous);
            return identity;
        }
        String scope=byId || audience!=null ? null : searchSubject(args);
        if (!byId && audience==null && named==null && Set.of("everyone","other").contains(args.path("subject").asString(""))) {
            String basis=args.hasNonNull("scopeBasis") ? text(args,"scopeBasis",500) : null;
            if (basis==null ? db.searchedPersonalScope(owner,turn) : !db.userNamedSubject(owner,turn,basis))
                return status("INVALID").put("instruction","Quote the shared matter from the current request in scopeBasis.");
        }
        var result = lookup(owner,audience,byId,item,selector,keywords,args,range,named,args.path("query").asString(""));
        if (!byId && audience==null) result.put("searchedSubject",named!=null ? "named" : scope==null ? "everyone" : scope);
        if (byId) return selectRevisionWindow(owner,audience,args,result);
        String rewrite=args.path("fallbackQuery").asString("").strip();
        boolean needsContext = !result.path("history").isEmpty() && result.path("revisions").isEmpty();
        String request=audience==null && (needsContext || !rewrite.isEmpty()) ? db.latestUserInput(owner,turn) : null;
        if (!rewrite.isEmpty() && rewrite.length()<=500 && mayRetry.getAsBoolean()) {
            boolean weak=!independentEvidence(result,request,selector);
            String alternate=terms(rewrite);
            if (weak && !alternate.equals("[]") && !alternate.equals(keywords) && db.hasSearchSources(owner,audience,turn) && mayRetry.getAsBoolean()) {
                var other=lookup(owner,audience,false,null,selector,alternate,args,range,named,rewrite);
                for (String key:List.of("revisions","history")) {
                    if (other.path(key).isEmpty()) continue;
                    var rows=new LinkedHashSet<JsonNode>();
                    other.path(key).forEach(rows::add);
                    result.path(key).forEach(rows::add);
                    var merged=result.putArray(key);
                    rows.stream().limit("history".equals(key) ? 8 : 12).forEach(merged::add);
                    result.put("queryVariant","reformulation");
                }
                if (audience==null && !"history".equals(selector) && !independentEvidence(result,request,selector) && mayRetry.getAsBoolean()) {
                    String subject=searchSubject(args);
                    var counts=new TreeMap<String,Integer>();
                    (args.path("query").asString()+" "+rewrite).codePoints()
                            .filter(c -> Character.UnicodeScript.of(c)==Character.UnicodeScript.HAN)
                            .limit(64).forEach(c -> counts.merge(Character.toString(c),1,Integer::sum));
                    if (counts.size()>=2) {
                        UUID anchor=db.characterAnchor(owner,json.writeValueAsString(counts),range.from(),range.until(),subject,named,request==null?"":request);
                        if (anchor!=null && mayRetry.getAsBoolean()) {
                            var hits=db.revisions(owner,anchor,"[]",range.from(),range.until(),true,subject,named);
                            if (!hits.isEmpty()) {
                                add(result,"revisions",hits);
                                result.put("queryVariant","characterOverlap");
                            }
                        }
                    }
                }
            }
        }
        if (audience==null && !result.path("history").isEmpty() && result.path("revisions").isEmpty()
                && request!=null && mayRetry.getAsBoolean()) {
            includeSourceContext(owner,result,request,target,range,scope,named);
        }
        if (audience==null && result.path("revisions").isEmpty() && result.path("history").isEmpty())
            result.put("searchFeedback", "No match. Absence is unconfirmed.");
        return selectRevisionWindow(owner,audience,args,result);
    }

    /** A short source may introduce its subject in one sentence and state the fact in the next. */
    private void includeSourceContext(String owner,ObjectNode result,String request,JsonNode target,Period range,
                                      String subject,String named) {
        var passages=new LinkedHashSet<JsonNode>();
        result.path("history").forEach(passages::add);
        if (passages.size()>=8) return;
        for (var anchor:List.copyOf(passages)) {
            if (anchor.has("collaboration") || anchor.has("nextOffset") || request.contains(anchor.path("quote").asString())) continue;
            int ordinal=anchor.path("fragment").asInt();
            var id=uuid(anchor,"sourceId");
            String version=anchor.path("sourceVersion").asString();
            for (int adjacent:List.of(ordinal+1,ordinal-1)) {
                if (adjacent<1 || passages.size()>=8) continue;
                var rows=db.history(owner,id,null,version,adjacent,null,"[]",date(target,"from",null),
                        target.hasNonNull("from") || target.hasNonNull("until") ? range.until() : null,
                        subject,named,range.from(),range.until());
                for (var row:rows) passages.add(json.readTree(row));
            }
            break;
        }
        var complete=result.putArray("history");
        passages.forEach(complete::add);
    }

    private static boolean independentEvidence(JsonNode result,String request,String selector) {
        var collections="history".equals(selector) ? List.of("history") : List.of("revisions");
        for (String collection:collections) {
            for (var entry:result.path(collection)) {
                String quote=entry.path("quote").asString("");
                if (request==null || quote.isEmpty() || !request.contains(quote)) return true;
            }
        }
        return false;
    }

    private ObjectNode selectRevisionWindow(String owner, UUID audience, JsonNode args, ObjectNode result) {
        if (audience!=null || !args.path("targetPeriod").isNull()) return result;
        var items=new LinkedHashSet<String>();
        for (var row:result.path("revisions")) items.add(row.path("itemId").asString());
        for (var passage:result.path("history"))
            for (var linked:passage.path("laterApplicableRevisions")) items.add(linked.path("itemId").asString());
        if (items.isEmpty()) return result;
        var alternatives=db.alternativePeriods(owner,json.writeValueAsString(items));
        if (alternatives.isEmpty()) return result;
        add(result,"dateChoices",alternatives);
        var ambiguous=new LinkedHashSet<String>();
        result.path("dateChoices").forEach(row->ambiguous.add(row.path("itemId").asString()));
        omitUnselected(result,"revisions",ambiguous);
        for (var passage:result.path("history")) omitUnselected((ObjectNode)passage,"laterApplicableRevisions",ambiguous);
        result.put("timeEvidence","Use memory_get with itemId and an optional asOf date to select a version.");
        return result;
    }

    private void omitUnselected(ObjectNode parent,String key,Set<String> ambiguous) {
        if (!parent.has(key)) return;
        var original=parent.path(key);
        var selected=parent.putArray(key);
        original.forEach(row->{if (!ambiguous.contains(row.path("itemId").asString())) selected.add(row);});
    }

    private static String searchSubject(JsonNode args) {
        // The conversation adapter normalizes the private default. Internal callers can scan all subjects.
        String subject=args.has("subject") ? args.path("subject").asString("owner") : null;
        return "everyone".equals(subject) ? null : subject;
    }

    private ObjectNode lookup(String owner, UUID audience, boolean byId, UUID item, String selector,
                              String keywords, JsonNode args, Period range, String named,String query) {
        var from=range.from();
        var until=range.until();
        var target=args.path("targetPeriod");
        var result=status("SUCCEEDED");
        result.putObject("revisionWindow")
                .put("basis",target.hasNonNull("from") || target.hasNonNull("until") ? "requested" : "current")
                .put("from",from.toString()).put("until",until.toString()).put("timeZone",zone.getId());
        if (audience != null) {
            var records = "history".equals(selector) || (byId && item==null) ? List.<String>of()
                    : db.shared(owner,audience,db.resourcePurpose(owner,audience),item,keywords,from,until);
            add(result,"revisions",records);
            return result;
        }
        String subject=byId ? null : searchSubject(args);
        if (!"history".equals(selector) && (!byId || item!=null)) {
            var lexical=db.revisions(owner,item,keywords,from,until,!byId,subject,named);
            String vector=byId ? null : inference.vector("query: "+query);
            var semantic=vector==null ? List.<MemoryMapper.Neighbor>of() : db.semantic(owner,vector,from,until,subject,named);
            add(result,"revisions",byId ? lexical : ranking.select(query,lexical,semantic,12));
        }
        if (!publishedOnly && !"revisions".equals(selector) && (!byId || item==null)) {
            UUID source = byId ? uuid(args,"sourceId") : null;
            String quote = byId && args.hasNonNull("quote") ? text(args,"quote",4000) : null;
            String version = byId && args.hasNonNull("sourceVersion") ? text(args,"sourceVersion",32) : null;
            Integer fragment = byId && args.hasNonNull("fragment") ? integer(args,"fragment") : null;
            Integer offset = byId && args.hasNonNull("offset") ? integer(args,"offset") : null;
            if ((offset != null || (byId && quote == null)) && (version == null || fragment == null))
                return status("INVALID").put("instruction","Use sourceId with the exact quote. Paging requires sourceVersion and fragment.");
            var history=db.history(owner,source,quote,version,fragment,offset,keywords,
                    date(target,"from",null),target.hasNonNull("from") || target.hasNonNull("until") ? until : null,subject,named,from,until);
            add(result,"history",byId ? history : ranking.select(query,history,List.of(),8));
        }
        return result;
    }

    private void add(ObjectNode target, String name, List<String> rows) {
        var array = target.putArray(name);
        rows.forEach(row -> array.add(json.readTree(row)));
    }

    private ObjectNode write(String owner, UUID turn, String tool, JsonNode args) {
        boolean create = tool.equals("memory_save");
        UUID item = create ? UUID.randomUUID() : uuid(args,"itemId");
        int base = create ? 0 : integer(args,"expectedRevision");
        if (!create && !Integer.valueOf(base).equals(db.current(owner,item))) return status("CONFLICT");
        String statement = text(args,"statement",2000);
        Evidence source = evidence(owner,turn,args);
        if (source == null) return evidenceFailure(owner,turn,args);
        if (create && (args.hasNonNull("itemId") || args.hasNonNull("expectedRevision")
                || args.hasNonNull("relationship") && !"independent".equals(args.path("relationship").asString(""))))
            return status("INVALID").put("instruction","Use memory_revise or memory_support for an existing item.");
        JsonNode fields = args.path("fields");
        if (!fields.isMissingNode() && !fields.isNull()) {
            if (!fields.isObject() || fields.size()>24) return status("INVALID");
            for (String key : fields.propertyNames()) {
                String value = text(fields,key,500);
                if (key.isBlank() || key.length()>80) return status("INVALID").put("instruction","Use a short, nonempty field name.");
                if (!source.quote().contains(value)) {
                    return status("INVALID").put("instruction","Each field text must be a verbatim substring of the quoted passage. "
                            + "Use an exact excerpt, or omit fields when no independently shareable excerpt is needed.");
                }
            }
        }
        var from = date(args,"validFrom",LocalDate.now(zone).atStartOfDay(zone).toOffsetDateTime());
        var until = date(args,"validUntil",null);
        if (until!=null && !until.isAfter(from)) return status("INVALID");
        if (args.path("candidate").asBoolean(false)) return status("INVALID")
                .put("instruction","Describe supported uncertainty in the statement itself, with its source.");
        db.registerReference(owner,source.id(),source.version(),source.quote());
        if (create) db.create(owner,item);
        int revision = db.nextRevision(item);
        db.revision(item,revision,base,"PUBLISHED",statement,
                fields.isObject() ? fields.toString() : "{}",from,until);
        db.evidence(item,revision,source.id(),source.version(),source.quote());
        String scope=args.path("subject").asString("");
        String mention=args.path("subjectMention").asString("").strip();
        if (Set.of("owner","other").contains(scope) && !mention.isEmpty() && mention.length()<=200 && source.quote().contains(mention)) {
            db.attributeEvidence(item,revision,source.id(),source.version(),source.quote(),scope,mention);
        }
        publish(item,revision,from,until);
        if (!db.published(owner,item,revision,statement,source.id(),source.version(),source.quote()))
            throw new IllegalStateException("Memory write not readable with its original evidence");
        return itemResult("SUCCEEDED",item,revision);
    }

    private void publish(UUID item, int revision, OffsetDateTime from, OffsetDateTime until) {
        if (until != null) db.keepTail(item,until);
        db.removeOverlaps(item,from,until);
        db.truncateEarlier(item,from);
        db.interval(item,revision,from,until);
        db.setCurrent(item,revision);
    }

    private ObjectNode support(String owner,UUID turn, JsonNode args) {
        UUID item = uuid(args,"itemId");
        int base = integer(args,"expectedRevision");
        if (base<1 || !Integer.valueOf(base).equals(db.current(owner,item))) return status("CONFLICT");
        Evidence source = evidence(owner,turn,args);
        if (source==null) return evidenceFailure(owner,turn,args);
        db.registerReference(owner,source.id(),source.version(),source.quote());
        boolean added = db.evidence(item,base,source.id(),source.version(),source.quote()) == 1;
        return itemResult("SUCCEEDED",item,base).put("sourceId",source.id().toString()).put("sourceVersion",source.version())
                .put("evidenceAdded",added);
    }

    private ObjectNode forget(String owner, UUID turn, JsonNode args) {
        ObjectNode result = status("SUCCEEDED");
        if (args.hasNonNull("itemId")) {
            UUID item = db.mergedItem(owner,uuid(args,"itemId"));
            if (db.current(owner,item) == null) return status("NOT_AVAILABLE");
            db.forgetEvidence(owner,item);
            db.forgetItem(owner,item);
            result.put("itemId",item.toString());
        } else {
            Evidence target = evidence(owner,null,args);
            if (target==null) return status("NOT_AVAILABLE");
            db.forgetFragment(owner,target.id(),target.version(),target.quote());
            result.put("sourceId",target.id().toString());
        }
        // A replay of the instruction can itself restate the forgotten material.
        // The command itself is not eligible background evidence.
        db.suppressForgetRequest(owner,turn);
        return result;
    }

    private ObjectNode grant(String owner,UUID turn,String tool,JsonNode args) {
        Evidence instruction = evidence(owner,turn,args);
        if (instruction == null) return evidenceFailure(owner,turn,args);
        if (tool.equals("memory_revoke")) {
            UUID id = uuid(args,"grantId");
            return db.revoke(owner,id) == 1 ? status("SUCCEEDED").put("grantId",id.toString()) : status("NOT_AVAILABLE");
        }
        UUID item = uuid(args,"itemId");
        UUID audience = uuid(args,"audienceId");
        int expected = integer(args,"expectedRevision");
        String field = text(args,"field",80);
        if (!db.audience(owner,audience) || !Integer.valueOf(expected).equals(db.current(owner,item))
                || !db.hasField(owner,item,expected,field)) return status("NOT_AVAILABLE");
        UUID id = UUID.randomUUID();
        String purpose=db.resourcePurpose(owner,audience);
        if (purpose==null || args.hasNonNull("purpose") && !purpose.equals(args.path("purpose").asString())) return status("NOT_AVAILABLE");
        var expiry=date(args,"expiresAt",null);
        if (expiry!=null && !expiry.isAfter(OffsetDateTime.now(zone))) return status("INVALID");
        db.grant(id,owner,item,audience,field,expected,bool(args,"continuous",false),instruction.id(),instruction.version(),purpose,expiry);
        var receipt=itemResult("SUCCEEDED",item,expected).put("grantId",id.toString()).put("purpose",purpose);
        if (expiry!=null) receipt.put("expiresAt",expiry.toString());
        return receipt;
    }

    private ObjectNode evidenceFailure(String owner,UUID turn,JsonNode args) {
        var unavailable=status("NOT_AVAILABLE");
        if (turn==null || !args.hasNonNull("sourceId")) return unavailable;
        UUID source=uuid(args,"sourceId");
        var choices=db.sourceChoices(owner,turn,source);
        if (choices.isEmpty()) return unavailable;
        unavailable.put("instruction","Cite an exact quote from one eligible passage supporting this operation.");
        unavailable.put("sourceId",source.toString()).put("sourceVersion",db.evidenceVersion(owner,turn,source,choices.getFirst()));
        unavailable.set("eligiblePassages",json.valueToTree(choices));
        return unavailable;
    }

    private Evidence evidence(String owner, UUID turn, JsonNode args) {
        UUID id = uuid(args,"sourceId");
        String quote;
        if (args.hasNonNull("quote")) quote = text(args,"quote",4000);
        else {
            if (turn==null) return null;
            var choices = db.sourceChoices(owner,turn,id);
            if (choices.size()!=1 || choices.getFirst().length()>4000) return null;
            quote = choices.getFirst();
        }
        String version = db.evidenceVersion(owner,turn,id,quote);
        return version == null ? null : new Evidence(id,version,quote);
    }

    private ObjectNode status(String value) { return json.createObjectNode().put("status",value); }
    private ObjectNode itemResult(String state, UUID item, int revision) {
        return status(state).put("itemId",item.toString()).put("revision",revision);
    }

    private static String text(JsonNode args,String field,int limit) {
        var node=args.path(field);
        if (!node.isString()) throw new InvalidArgument(field+" must be a string.");
        String value=node.asString().strip();
        if (value.isEmpty() || value.length()>limit || value.indexOf(0)>=0) throw new InvalidArgument(field+" requires nonempty text within "+limit+" characters. Use JSON null for an unspecified optional value.");
        return value;
    }
    private static UUID uuid(JsonNode args,String field) {
        try { return UUID.fromString(text(args,field,36)); }
        catch (IllegalArgumentException e) { throw new InvalidArgument(field+" must be a UUID from the current input or a tool result. Use JSON null for an unspecified optional reference."); }
    }
    private static int integer(JsonNode args,String field) {
        var value=args.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt()<0) throw new InvalidArgument(field+" must be a nonnegative integer.");
        return value.asInt();
    }
    private static boolean bool(JsonNode args,String field,boolean fallback) {
        if (!args.hasNonNull(field)) return fallback;
        if (!args.path(field).isBoolean()) throw new InvalidArgument(field+" must be a boolean.");
        return args.path(field).asBoolean();
    }
    private OffsetDateTime date(JsonNode args,String field,OffsetDateTime fallback) {
        if (!args.hasNonNull(field)) return fallback;
        String value = text(args,field,64);
        return value.length()==10 ? LocalDate.parse(value).atStartOfDay(zone).toOffsetDateTime() : OffsetDateTime.parse(value);
    }

    // Lexical ranking features only. This tokenizer never chooses a tool or authorizes an operation.
    private String terms(String input) {
        var features = new LinkedHashSet<String>();
        String value = input.toLowerCase(Locale.ROOT);
        var words = BreakIterator.getWordInstance(Locale.ROOT);
        words.setText(value);
        int start = words.first();
        for (int end=words.next();end!=BreakIterator.DONE && features.size()<96;start=end,end=words.next()) {
            String word=value.substring(start,end);
            if (!Character.isLetterOrDigit(word.codePointAt(0))) continue;
            features.add(word);
            int[] chars=word.codePoints().toArray();
            for (int i=1;i<chars.length && features.size()<96;i++) {
                if (Character.UnicodeScript.of(chars[i])==Character.UnicodeScript.HAN)
                    features.add(new String(chars,i-1,2));
            }
        }
        return json.writeValueAsString(features);
    }

    private String fingerprint(String tool,JsonNode args) {
        @SuppressWarnings("unchecked") var canonical = new TreeMap<String,Object>(json.convertValue(args,Map.class));
        if (canonical.get("fields") instanceof Map<?,?> fields) canonical.put("fields",new TreeMap<>(fields));
        return Sha256.hex(tool+"\n"+json.writeValueAsString(canonical));
    }
    private record Evidence(UUID id,String version,String quote) {}
    private record Period(OffsetDateTime from, OffsetDateTime until) {}
    private static final class InvalidArgument extends RuntimeException {
        InvalidArgument(String instruction) { super(instruction); }
    }
}
