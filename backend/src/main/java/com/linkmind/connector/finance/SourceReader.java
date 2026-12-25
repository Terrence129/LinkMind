package com.linkmind.connector.finance;

import com.linkmind.connector.*;
import com.linkmind.connector.protocol.*;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.*;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.ReadResult.Item;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.*;
import tools.jackson.databind.json.JsonMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static com.linkmind.finance.data.evidence.Quality.*;
import static com.linkmind.connector.finance.SourceDispatch.Rejected;

/** A single read-only source family per operation. The generic connector ledger never receives these bodies. */
@Component
public final class SourceReader {
    static final JsonMapper JSON=JsonMapper.builder(JsonFactory.builder().streamReadConstraints(StreamReadConstraints.builder()
            .maxNestingDepth(48).maxDocumentLength(16*1024*1024).maxNumberLength(64).maxStringLength(2*1024*1024).build()).build())
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final String HKMA="https://api.hkma.gov.hk/public/market-data-and-statistics/"
            +"monthly-statistical-bulletin/er-ir/er-eeri-daily?column=end_of_day&filter=";
    private final SourceRights rights;
    private final Instruments instruments;
    private final ConnectorMapper connections;
    private final Connections credentials;
    private final ConnectorHttp http;
    private final ConnectorTransport mcp;
    private final DispatchMapper db;
    private final TransactionTemplate tx;
    private final String client;
    private final FilingImport parser;

    public SourceReader(SourceRights rights, Instruments instruments, ConnectorMapper connections, Connections credentials,
                        ConnectorHttp http, ConnectorTransport mcp, DispatchMapper db, TransactionTemplate tx, FilingImport parser,
                        @Value("${linkmind.finance.sec-user-agent:}") String client) {
        this.rights=rights;
        this.instruments=instruments;
        this.connections=connections;
        this.credentials=credentials;
        this.http=http;
        this.mcp=mcp;
        this.db=db;
        this.tx=tx;
        this.client=client;
        this.parser=parser;
    }

    record Key(String owner,String family,String dataset,String market,String region,String policyVersion,
                       SourceRights.Policy policy,UUID connection,Long connectionVersion,long rightsVersion,
                       Instant expiresAt,Purpose purpose,String destination,Query query,UUID refresh) {}

    // For approved offers the version digest includes the protocol. The complete policy, consent
    // generation, fixed connection and exact expiry below must still match, including quota domain.
    static Key semanticKey(Query query,Access access,RightsMapper.Grant g,SourceRights.Policy policy) {
        String version=g.policyVersion().startsWith("offer/")?"offer":g.policyVersion();
        return new Key(g.owner(),g.family(),g.dataset(),g.market(),g.region(),version,policy,g.connectionId(),
                g.connectionVersion(),g.version(),g.expiresAt(),access.purpose(),access.destination(),query,
                query.freshness()==Query.Freshness.REFRESH?access.operationId():null);
    }

    private final ConcurrentMap<Key,CompletableFuture<ReadResult>> pending=new ConcurrentHashMap<>();

    public ReadResult read(Query query, Access access, BooleanSupplier active) {
        var fields=query.fields().stream().map(Query.Field::metric).toList();
        var grant=rights.current(access,fields);
        if (grant.isEmpty() || !active.getAsBoolean()) return failed(query,access,null,"permission_denied");
        var g=grant.get();
        var policy=rights.policy(g);
        if (!"hkma".equals(g.family()) && !policy.permits(Purpose.SEND_IDENTIFIER,g.family()))
            return failed(query,access,null,"identifier_denied");
        try { validate(query,access); }
        catch (Rejected invalid) { return failed(query,access,null,invalid.getMessage()); }
        if (policy.unitCostMicros()==null) return failed(query,access,null,"cost_unknown");
        if (policy.unitCostMicros()>access.budget().costMicros() || access.budget().requests()<1
                || !access.budget().deadline().isAfter(Instant.now())) return failed(query,access,null,"budget");
        var key=semanticKey(query,access,g,policy);
        var future=new CompletableFuture<ReadResult>();
        var running=pending.putIfAbsent(key,future);
        if (running!=null) {
            try {
                var result=running.get(Math.max(1,Duration.between(Instant.now(),access.budget().deadline()).toMillis()),
                        TimeUnit.MILLISECONDS);
                if (!active.getAsBoolean() || !access.budget().deadline().isAfter(Instant.now())
                        || rights.current(access,fields).isEmpty()
                        || rights.db().current(access.owner(),result.rightsRef()).isEmpty())
                    return failed(query,access,null,"access_changed");
                return new ReadResult(result.operationId(),result.rightsRef(),result.rightsVersion(),result.sourceFamily(),
                        result.items(),0,0L,result.gaps());
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return failed(query,access,null,"cancelled");
            } catch (ExecutionException | TimeoutException unavailable) { return failed(query,access,null,"deadline"); }
        }
        try {
            var result=execute(query,access,active,fields,g,policy);
            future.complete(result);
            return result;
        } finally {
            if (!future.isDone()) future.completeExceptionally(new Rejected("unavailable"));
            pending.remove(key,future);
        }
    }

    private ReadResult execute(Query query,Access a,BooleanSupplier active,List<String> fields,RightsMapper.Grant grant,
                               SourceRights.Policy policy) {
        SourceDispatch gate=null;
        try {
            gate=new SourceDispatch(a,rights,fields,policy,db,tx,()->active.getAsBoolean()
                    && (grant.connectionId()==null || connections.account(a.owner(),grant.connectionId())
                    .filter(c->!"ASK".equals(credentials.reviewMode(c))).isPresent()));
            gate.check();
            List<Item> rows=switch (grant.family()) {
                case "hkma" -> fx(query,a,gate);
                case "sec" -> filings(query,a,gate);
                case "fuyao","longbridge" -> market(query,a,gate,grant,policy);
                default -> throw new Rejected("unsupported_source");
            };
            gate.check();
            var gaps=rows.stream().map(Item::quality).map(Quality::reason).filter(Objects::nonNull).distinct().toList();
            return new ReadResult(a.operationId(),a.rightsRef(),a.rightsVersion(),a.sourceFamily(),rows,
                    gate.requests(),gate.cost(),gaps);
        } catch (Rejected refused) {
            return failed(query,a,gate,refused.getMessage());
        } catch (ConnectorHttp.InterruptedRequest timeout) {
            return failed(query,a,gate,"network_unavailable");
        } catch (ConnectorTransport.AuthRequired denied) {
            return failed(query,a,gate,"permission_denied");
        } catch (RuntimeException invalid) {
            return failed(query,a,gate,"invalid_provider_response");
        }
    }

    static void validate(Query q,Access access) {
        String family=access.sourceFamily();
        if (access.protocol()==Access.Protocol.LOCAL || !"fuyao".equals(family) && access.protocol()!=Access.Protocol.REST)
            throw new Rejected("protocol_denied");
        if (q.adjustment().method()==Query.Method.TOTAL_RETURN
                || q.adjustment().method()!=Query.Method.NONE && !"daily".equals(access.dataset()))
            throw new Rejected("unsupported_adjustment");
        if (q.freshness()==Query.Freshness.HISTORICAL && !"sec".equals(family))
            throw new Rejected("historical_version_unavailable");
        if (q.view()==KnowledgeView.PROVIDER) throw new Rejected("delivery_evidence_unavailable");
        if (q.freshness()==Query.Freshness.REALTIME && !"quote".equals(access.dataset())) throw new Rejected("not_realtime");
        for (var field:q.fields()) {
            if (!field.version().equals("1") || !field.session().equals(q.fields().getFirst().session()))
                throw new Rejected("incompatible_fields");
            var allowed=switch(family) {
                case "fuyao" -> MarketRows.FIELDS.getOrDefault(access.dataset(),Map.of()).keySet();
                case "longbridge" -> Set.of("price","previousClose","volume","turnover");
                case "sec" -> Set.of("filing","original","attachments");
                case "hkma" -> Set.of("rate");
                default -> Set.<String>of();
            };
            if (!allowed.contains(field.metric())) throw new Rejected("unsupported_field");
            String unit=switch(field.metric()) {
                case "price","previousClose","open","high","low","change" -> "price";
                case "volume" -> "shares";
                case "changeRate" -> "ratio";
                case "rate" -> "fx";
                case "filing","original","attachments" -> "document";
                default -> "money";
            };
            if (!unit.equals(field.unit())) throw new Rejected("unit_mismatch");
        }
    }

    private List<Item> fx(Query q,Access a,SourceDispatch gate) {
        if (!"fx".equals(a.dataset()) || q.subjects().size()!=1 || !"HKD".equals(q.fields().getFirst().currency()))
            throw new Rejected("unsupported_fx");
        var day=q.period().end();
        var response=gate.exchange(()->http.sendLimited("GET",HKMA+day,Map.of("Accept","application/json"),
                null,gate.bytes(),gate.millis()));
        return List.of(MarketRows.hkma(q.subjects().getFirst(),day,JSON.readTree(response.body()),Instant.now()));
    }

    private String cik(Access a,Subject s,Query query,SourceDispatch gate) {
        var rows=instruments.db().cik(a.owner(),s.issuerId(),s.effectiveOn()).stream()
                .filter(row -> JSON.readValue(row.time(),InformationTime.class).visible(query.asOf(),query.view())).toList();
        var ids=rows.stream().map(row->SecFilings.padded(row.id())).distinct().toList();
        if (ids.size()!=1) throw new Rejected("ambiguous_issuer");
        gate.identifiers(rows.stream().map(InstrumentMapper.Cik::rightsRef).toList());
        return ids.getFirst();
    }

    private List<Item> filings(Query q,Access a,SourceDispatch gate) {
        if (!"US".equals(a.market()) || !"filing".equals(a.dataset())) throw new Rejected("unsupported_source");
        if ("original".equals(q.fields().getFirst().metric())) {
            var grant=rights.current(a,Set.of("filing","original")).orElseThrow(()->new Rejected("permission_denied"));
            if (!rights.policy(grant).permits(Purpose.CALCULATE,Access.OWNER_WEB)) throw new Rejected("permission_denied");
        }
        var sec=new SecFilings(http,client,gate);
        var rows=new ArrayList<Item>();
        for (var s:q.subjects()) {
            var catalog=sec.catalog(cik(a,s,q,gate),q.period().from(),q.period().end());
            int before=rows.size();
            var metric=q.fields().getFirst().metric();
            var target=q.fields().getFirst().session().split(":",-1);
            if (q.fields().size()!=1 || !"filing".equals(metric) && (target.length>2
                    || !target[0].matches("[0-9]{10}-[0-9]{2}-[0-9]{6}")
                    || target.length==2 && (!"original".equals(metric) || !SecFilings.safe(target[1]))))
                throw new Rejected("invalid_accession");
            for (var filing:catalog) {
                if (!"filing".equals(metric) && !filing.accession().equals(target[0])) continue;
                Instant received=Instant.now();
                var time=filing.information(received);
                if (!time.visible(q.freshness()==Query.Freshness.HISTORICAL?q.asOf():received,q.view())) continue;
                var fields=new LinkedHashMap<String,String>();
                fields.put("form",filing.form());
                fields.put("filedOn",filing.filed().toString());
                if (filing.reportDate()!=null) fields.put("reportDate",filing.reportDate().toString());
                if ("filing".equals(metric)) {
                    rows.add(new Item(s,filing.accession(),filing.url(),time,fields,
                            Quality.available().with(Flag.UNVERIFIED,"catalog_date_only")));
                } else if ("attachments".equals(metric)) {
                    for (String file:sec.attachments(filing)) {
                        var info=new LinkedHashMap<>(fields);
                        info.put("file",file);
                        rows.add(new Item(s,filing.accession(),filing.base()+file,filing.information(Instant.now()),info,
                                Quality.available().with(Flag.UNVERIFIED,"attachment_index")));
                    }
                } else {
                    String file=target.length==2?target[1]:filing.primary();
                    var bytes=sec.document(filing,file);
                    var parsed=parser.sec(a,bytes);
                    var extracted=filing.information(Instant.now());
                    if (q.freshness()==Query.Freshness.HISTORICAL && !extracted.visible(q.asOf(),q.view())) continue;
                    for (var c:parsed.candidates()) {
                        var info=new LinkedHashMap<>(fields);
                        info.put("file",file);
                        info.put("metric",c.metric());
                        if (c.raw()!=null) info.put("raw",c.raw());
                        if (c.value()!=null) info.put("value",c.value());
                        if (c.period()!=null) info.put("end",c.period().end().toString());
                        if (c.period()!=null && c.period().start()!=null) info.put("start",c.period().start().toString());
                        if (c.unit()!=null) info.put("unit",c.unit());
                        if (c.currency()!=null) info.put("currency",c.currency());
                        if (c.taxonomy()!=null) info.put("taxonomy",c.taxonomy());
                        if (c.scale()!=null) info.put("scale",c.scale());
                        if (c.sign()!=null) info.put("sign",c.sign());
                        if (c.decimals()!=null) info.put("decimals",c.decimals().toString());
                        info.put("dimensions",new TreeMap<>(c.dimensions()).toString());
                        var quality=c.quality();
                        if (quality.presence()!=Presence.AVAILABLE) {
                            rows.add(MarketRows.gap(s,quality.presence(),quality.reason()));
                            continue;
                        }
                        rows.add(new Item(s,filing.accession(),filing.base()+file+" · "+c.locator(),extracted,info,quality));
                    }
                }
            }
            if (rows.size()==before) rows.add(MarketRows.gap(s,Presence.MISSING,"no_visible_filing"));
        }
        return rows;
    }

    private List<Item> market(Query q,Access a,SourceDispatch gate,RightsMapper.Grant grant,SourceRights.Policy policy) {
        boolean bridge="longbridge".equals(grant.family());
        if (grant.connectionId()==null) throw new Rejected("key_required");
        var account=connections.account(a.owner(),grant.connectionId()).filter(c->"READY".equals(c.status())
                && c.version()==grant.connectionVersion()).orElseThrow(()->new Rejected("access_changed"));
        if (bridge && (!"quote".equals(a.dataset()) || !Set.of("HK","US").contains(a.market())
                || !credentials.view(account).allowed().contains("quote") || "ASK".equals(credentials.reviewMode(account))))
            throw new Rejected("quote_not_authorized");
        var symbols=new ArrayList<MarketRows.Symbol>();
        var missing=new HashMap<Subject,Item>();
        for (var s:q.subjects()) {
            if (s.listingId()==null) { missing.put(s,MarketRows.gap(s,Presence.UNKNOWN,"listing_required")); continue; }
            var matches=instruments.resolve(a.owner(),s.listingId().toString(),a.market(),s.effectiveOn(),q.asOf(),q.view(),
                    Instruments.Level.LISTING,Purpose.DISPLAY,Access.OWNER_WEB);
            if (matches.size()!=1 || !s.equals(matches.getFirst().subject())) {
                missing.put(s,MarketRows.gap(s,Presence.UNKNOWN,"ambiguous_listing"));
                continue;
            }
            var m=matches.getFirst();
            if (q.fields().stream().anyMatch(f->Set.of("price","money").contains(f.unit()) && !f.currency().equals(m.currency()))) {
                missing.put(s,MarketRows.gap(s,Presence.UNSUPPORTED,"currency_mismatch"));
                continue;
            }
            gate.identifiers(m.rightsRefs());
            String symbol=m.symbol();
            if (bridge && "HK".equals(m.market())) symbol=symbol.replaceFirst("^0+","");
            symbols.add(new MarketRows.Symbol(s,symbol+"."+(bridge?m.market():m.venue()),m.currency()));
        }
        var grouped=new HashMap<Subject,List<Item>>();
        int limit=bridge?500:a.protocol()==Access.Protocol.MCP && !"quote".equals(a.dataset())?1:10;
        for (int i=0;i<symbols.size();i+=limit) {
            var batch=symbols.subList(i,Math.min(i+limit,symbols.size()));
            var codes=batch.stream().map(MarketRows.Symbol::code).toList();
            try {
                gate.check();
                var response=bridge?JSON.readTree(Longbridge.request(http,credentials.quoteKey(account),codes,gate))
                        :Fuyao.data(http,mcp,credentials,account,a,gate,q,codes);
                boolean bmp=bridge && "HK".equals(a.market()) && !policy.fields().contains("lv1");
                for (var item:MarketRows.decode(a.dataset(),batch,q,requireData(response),Instant.now(),policy.delaySeconds(),bridge,bmp))
                    grouped.computeIfAbsent(item.subject(),k->new ArrayList<>()).add(item);
            } catch (RuntimeException failure) {
                String reason=failure instanceof Rejected ? failure.getMessage():
                        failure instanceof ConnectorHttp.InterruptedRequest?"network_unavailable":
                        failure instanceof ConnectorTransport.AuthRequired?"permission_denied":"invalid_provider_response";
                for (var s:symbols.subList(i,symbols.size()))
                    missing.put(s.subject(),MarketRows.gap(s.subject(),presence(reason),reason));
                break;
            }
        }
        var ordered=new ArrayList<Item>();
        for (var s:q.subjects()) if (missing.containsKey(s)) ordered.add(missing.get(s)); else ordered.addAll(grouped.get(s));
        return ordered;
    }

    static JsonNode requireData(JsonNode response) {
        if (response==null || !response.path("code").isIntegralNumber() || !"0".equals(response.get("code").asString())
                || !response.path("data").isObject()) throw new Rejected("business_failure");
        return response.get("data");
    }

    private static Presence presence(String reason) {
        return switch(reason) {
            case "permission_denied","protocol_denied","access_changed","identifier_denied","review_required",
                 "quote_not_authorized","tool_not_authorized","budget" -> Presence.DENIED;
            case "unsupported_adjustment","unsupported_source","unsupported_field","unit_mismatch",
                 "unsupported_fx","not_realtime","unsupported_symbols" -> Presence.UNSUPPORTED;
            case "cost_unknown","quota_unknown","ambiguous_issuer","key_required","sec_client_identity_required",
                 "delivery_evidence_unavailable","historical_version_unavailable" -> Presence.UNKNOWN;
            default -> Presence.FAILED;
        };
    }
    private static ReadResult failed(Query q,Access a,SourceDispatch gate,String reason) {
        return new ReadResult(a.operationId(),a.rightsRef(),a.rightsVersion(),a.sourceFamily(),
                q.subjects().stream().map(s->MarketRows.gap(s,presence(reason),reason)).toList(),gate==null?0:gate.requests(),
                gate==null?0L:gate.cost(),List.of(reason));
    }
}
