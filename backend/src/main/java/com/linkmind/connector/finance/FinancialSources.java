package com.linkmind.connector.finance;

import com.linkmind.Sha256;
import com.linkmind.account.AccountAccess;
import com.linkmind.connector.*;
import com.linkmind.finance.data.instrument.Instruments;
import com.linkmind.finance.data.evidence.EvidenceStore;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.*;
import com.linkmind.finance.data.source.RightsMapper.Grant;
import jakarta.servlet.http.HttpServletRequest;
import com.linkmind.conversation.ConversationSchema;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.*;
import java.time.Instant;
import java.util.*;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;

/** The deployment supplies the reviewed ceiling as JSON. No credentials in the offers.
 * The owner's only choices are to approve that exact version or to revoke it. */
@RestController
@RequestMapping("/api/connectors/financial-sources")
public final class FinancialSources {
    record Offer(String owner,String family,Protocol protocol,String market,String dataset,String region,
                 UUID connectionId,Long connectionVersion,Instant expiresAt,SourceRights.Policy policy,
                 List<Instruments.Identity> identities,List<Instruments.Relation> relations) {
        Offer {
            identities=identities==null?List.of():List.copyOf(identities);
            relations=relations==null?List.of():List.copyOf(relations);
            if (owner.isBlank() || family.isBlank() || region.isBlank() || expiresAt==null || policy==null
                    || !Set.of("CN","HK","US").contains(market)
                    || !policy.permits(Purpose.READ,OWNER_WEB) || !policy.permits(Purpose.DISPLAY,OWNER_WEB)
                    || (connectionId==null)!=(connectionVersion==null)
                    || (connectionId!=null)!=Set.of("longbridge","fuyao","connector").contains(family)
                    || "connector".equals(family) && policy.fields().stream().anyMatch(field->!field.startsWith("/"))
                    || !"identity".equals(dataset) && (!identities.isEmpty() || !relations.isEmpty())
                    || !supported(family,protocol,market,dataset)) throw new IllegalArgumentException("invalid_offer");
        }

        private static boolean supported(String family,Protocol protocol,String market,String dataset) {
            return switch (family) {
                case "connector" -> protocol!=Protocol.LOCAL && dataset.matches("[A-Za-z0-9_.-]{1,128}");
                case "sec" -> protocol==Protocol.REST && "US".equals(market) && "filing".equals(dataset);
                case "hkma" -> protocol==Protocol.REST && "HK".equals(market) && "fx".equals(dataset);
                case "longbridge" -> protocol==Protocol.REST && !"CN".equals(market) && "quote".equals(dataset);
                case "fuyao" -> protocol!=Protocol.LOCAL && "CN".equals(market) && Fuyao.PATHS.containsKey(dataset);
                case "reviewed","issuer","exchange","licensed" ->
                        protocol==Protocol.LOCAL && Set.of("identity","filing").contains(dataset);
                default -> false;
            };
        }

        Grant grant(UUID id,String version,ObjectMapper json) {
            return new Grant(owner,id,1,family,protocol.name(),market,dataset,region,version,connectionId,
                    connectionVersion,Instant.now(),expiresAt,json.writeValueAsString(policy));
        }

        void register(Instruments instruments, UUID id) {
            if (identities.isEmpty() && relations.isEmpty()) return;
            instruments.register(owner,identities.stream().map(v->new Instruments.Identity(v.id(),v.kind(),v.namespace(),
                    v.externalId(),v.label(),v.assetType(),v.market(),v.venue(),v.counter(),v.currency(),v.from(),v.to(),
                    v.time(),v.sourceVersion(),v.locator(),id)).toList(),relations.stream().map(r->new Instruments.Relation(
                    r.fromId(),r.toId(),r.kind(),r.ratio(),r.from(),r.to(),r.time(),r.sourceVersion(),r.locator(),id)).toList());
        }
    }
    private final Map<String,Offer> offers;
    private final SourceRights rights;
    private final AccountAccess accounts;
    private final ConnectorMapper db;
    private final Connections connections;
    private final TransactionTemplate tx;
    private final Instruments instruments;
    private final ConversationSchema schema;
    private final EvidenceStore evidence;

    public FinancialSources(Environment env,SourceRights rights,AccountAccess accounts,ConnectorMapper db,
                            Connections connections,TransactionTemplate tx,Instruments instruments,
                            ConversationSchema schema,EvidenceStore evidence) {
        this.evidence=evidence;
        this.schema=schema;
        this.rights=rights;
        this.accounts=accounts;
        this.db=db;
        this.connections=connections;
        this.tx=tx;
        this.instruments=instruments;
        offers=reviewed(env.getProperty("linkmind.finance.offers","[]"));
        schema.beforeReady(() -> {
            // The first workspace request may itself be transactional and may still roll back.
            var retirement=new TransactionTemplate(Objects.requireNonNull(tx.getTransactionManager()));
            retirement.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            retirement.executeWithoutResult(status -> rights.db().retire(rights.json().writeValueAsString(offers.keySet())));
        });
    }

    static Map<String,Offer> reviewed(String data) {
        var array=SourceReader.JSON.readTree(data);
        if (!array.isArray() || array.size()>1024) throw new IllegalArgumentException("invalid_source_list");
        var result=new LinkedHashMap<String,Offer>();
        for (var item:array) {
            // Hash the original reviewed object. A changed expiry, source or permission requires renewed consent.
            String version="offer/"+Sha256.hex(SourceReader.JSON.writeValueAsBytes(item));
            Offer offer=SourceReader.JSON.readerFor(Offer.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(item);
            if (result.putIfAbsent(version,offer)!=null) throw new IllegalArgumentException("duplicate_source");
        }
        return Collections.unmodifiableMap(result);
    }

    // Migrations are lazy. Keep the existing health endpoint usable when the database is offline.
    @Scheduled(fixedDelay=60000)
    public void maintain() {
        if (!schema.isReady()) return;
        rights.db().expireOffers();
        for (var owner:evidence.db().expiredOwners()) evidence.expire(owner);
    }

    private boolean available(Offer offer) {
        if (!offer.expiresAt().isAfter(Instant.now())) return false;
        if (offer.connectionId()==null) return true;
        return db.account(offer.owner(),offer.connectionId()).filter(c->c.version()==offer.connectionVersion()
                && "READY".equals(c.status())).filter(c->switch(offer.family()) {
            case "connector" -> !FinancialEndpoints.restricted(c.endpoint()) && connections.view(c).allowed().contains(offer.dataset());
            case "longbridge" -> "API_KEY".equals(c.auth()) && Longbridge.SERVICE.equals(c.serviceId())
                    && Longbridge.ENDPOINT.equals(c.endpoint());
            case "fuyao" -> "API_KEY".equals(c.auth()) && (Fuyao.HOST+"/mcp/a-share").equals(c.endpoint());
            default -> false;
        }).isPresent();
    }

    record View(String version,UUID rightsRef,String family,Protocol protocol,String market,String dataset,String region,
                UUID connectionId,Instant expiresAt,List<String> fields,List<String> uses,String basis,String attribution,
                Long unitCostMicros,int daily,int delaySeconds,long cacheSeconds,boolean available) {}

    @GetMapping
    List<View> list(HttpServletRequest req) {
        var owner=accounts.requireWorkspace(req);
        var current=rights.db().activeOffers(owner);
        var views=new ArrayList<View>();
        offers.forEach((version,o)->{
            if (!o.owner().equals(owner)) return;
            var policy=o.policy();
            var active=current.stream().filter(g->g.policyVersion().equals(version)).map(Grant::id).findFirst();
            var uses=new ArrayList<String>();
            policy.permissions().forEach((purpose,recipients)->recipients.forEach((destination,decision)->{
                if (decision==SourceRights.Decision.ALLOW) uses.add(purpose.name()+" · "+destination);
            }));
            views.add(new View(version,active.orElse(null),o.family(),o.protocol(),o.market(),o.dataset(),o.region(),
                    o.connectionId(),o.expiresAt(),policy.fields().stream().filter(f->!f.startsWith("sha256:")).sorted().toList(),
                    uses.stream().sorted().toList(),policy.basis(),policy.attribution(),policy.unitCostMicros(),
                    policy.daily(),policy.delaySeconds(),policy.cacheSeconds(),available(o)));
        });
        return views;
    }

    record Selection(String version,UUID rightsRef) {}

    @PostMapping("/approve")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void approve(HttpServletRequest req,@RequestBody Selection input) {
        String owner=accounts.requireWorkspace(req);
        var o=offers.get(input.version());
        if (o==null || !o.owner().equals(owner) || input.rightsRef()!=null) throw denied();
        tx.executeWithoutResult(status->{
            rights.db().lock(owner);
            if (!available(o)) throw denied();
            if (rights.db().activeOffers(owner).stream().anyMatch(g->g.policyVersion().equals(input.version()))) return;
            var id=UUID.randomUUID();
            rights.db().insert(o.grant(id,input.version(),rights.json()));
            o.register(instruments,id);
            if (rights.db().current(owner,id).isEmpty()) throw denied();
        });
    }

    @PostMapping("/revoke")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(HttpServletRequest req,@RequestBody Selection input) {
        String owner=accounts.requireWorkspace(req);
        tx.executeWithoutResult(status->{
            rights.db().lock(owner);
            var g=rights.db().current(owner,input.rightsRef()).filter(row->row.policyVersion().startsWith("offer/")
                    && row.policyVersion().equals(input.version())).orElseThrow(FinancialSources::denied);
            if (!rights.revoke(owner,g.id(),g.version())) throw denied();
            evidence.expire(owner);
        });
    }

    record KeyInput(String account,Longbridge.QuoteKey credentials) {
        @Override public String toString() { return "[quote setup]"; }
    }

    @PostMapping("/quote-key")
    Connections.View key(HttpServletRequest req,@RequestBody KeyInput input) {
        var owner=accounts.requireWorkspace(req);
        if (input.credentials()==null) throw denied();
        return connections.connectQuotes(owner,input.account(),input.credentials());
    }

    private static ResponseStatusException denied() { return new ResponseStatusException(HttpStatus.CONFLICT); }
}
