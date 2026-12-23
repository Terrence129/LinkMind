package com.linkmind.connector.finance;

import com.linkmind.connector.protocol.ConnectorHttp;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import org.springframework.transaction.support.*;
import tools.jackson.databind.JsonNode;
import java.time.*;
import java.util.*;
import java.util.function.*;

/** Scope lasts for exactly one logical operation. Dispatch and settlement use separate short transactions. */
final class SourceDispatch implements ConnectorHttp.Guard {
    static final class Rejected extends IllegalArgumentException {
        Rejected(String reason) { super(reason); }
    }
    private final Access access;
    private final SourceRights rights;
    private final Collection<String> fields;
    private final SourceRights.Policy policy;
    private final DispatchMapper db;
    private final TransactionTemplate tx;
    private final BooleanSupplier active;
    private final String quota;
    private final Set<UUID> identities=new HashSet<>();
    private int requests;
    private int left;
    private long cost;
    private final ZoneId zone;

    SourceDispatch(Access access, SourceRights rights, Collection<String> fields, SourceRights.Policy policy,
                   DispatchMapper db, TransactionTemplate tx, BooleanSupplier active) {
        this.access=access;
        this.rights=rights;
        this.fields=List.copyOf(fields);
        this.policy=policy;
        this.db=db;
        this.tx=tx;
        this.active=active;
        if (policy.unitCostMicros()==null) throw new Rejected("cost_unknown");
        if (policy.quotaDomain()==null || policy.quotaDomain().isBlank() || policy.perSecond()<1
                || policy.parallel()<1 || policy.daily()<1) throw new Rejected("quota_unknown");
        // The reviewed domain is shared by all protocols and accounts using the same upstream credential.
        quota="sec".equals(access.sourceFamily())?"sec:shared":access.sourceFamily()+":"+policy.quotaDomain();
        zone=switch (access.market()) {
            case "US" -> ZoneId.of("America/New_York");
            case "HK" -> MarketRows.HK;
            default -> MarketRows.SH;
        };
        left=access.budget().bytes();
    }

    void identifiers(Collection<UUID> refs) {
        if (refs.isEmpty()) throw new Rejected("identifier_denied");
        identities.addAll(refs);
    }

    void check() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new Rejected("transaction_open");
        if (!active.getAsBoolean() || rights.current(access,fields).isEmpty()) throw new Rejected("access_changed");
        if (!identities.isEmpty() && !rights.allows(access.owner(),identities,Purpose.SEND_IDENTIFIER,access.sourceFamily()))
            throw new Rejected("identifier_denied");
        if (!access.budget().deadline().isAfter(Instant.now())) throw new Rejected("deadline");
    }

    int requests() { return requests; }
    long cost() { return cost; }
    int bytes() { return Math.min(left,16*1024*1024); }
    long millis() { return Duration.between(Instant.now(),access.budget().deadline()).toMillis(); }

    @Override public ConnectorHttp.Response exchange(Supplier<ConnectorHttp.Response> request) {
        check();
        var a=access;
        if (requests>=a.budget().requests() || left<=0 || policy.unitCostMicros()>a.budget().costMicros()-cost)
            throw new Rejected("budget");
        int number=requests+1;
        var day=LocalDate.now(zone);
        tx.executeWithoutResult(status -> {
            db.lock(quota);
            var usage=db.usage(quota,day.atStartOfDay(zone).toInstant());
            if (usage.daily()>=policy.daily()) throw new Rejected("daily_limited");
            if (usage.retryAt()!=null && usage.retryAt().isAfter(Instant.now())) throw new Rejected("cooldown");
            int limit=Math.min(policy.perSecond(),switch(a.sourceFamily()) {
                case "sec" -> 8;
                case "longbridge" -> 10;
                default -> Integer.MAX_VALUE;
            });
            int parallel=Math.min(policy.parallel(),a.budget().concurrency());
            if ("longbridge".equals(a.sourceFamily())) parallel=Math.min(parallel,5);
            if (usage.recent()>=limit || usage.active()>=parallel) throw new Rejected("rate_limited");
            if (db.claim(a.owner(),a.operationId(),number,a.rightsRef(),quota,policy.unitCostMicros())!=1)
                throw new Rejected("already_dispatched_or_revoked");
        });
        try { check(); }
        catch (RuntimeException unavailable) {
            db.cancelled(a.owner(),a.operationId(),number);
            throw unavailable;
        }
        requests=number;
        cost+=policy.unitCostMicros();
        String state="transport_failed";
        Instant retry=null;
        try {
            var response=request.get();
            int status=response.status();
            left-=response.body().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (left<0) throw new Rejected("response_size");
            String reason=classify(status,response.body());
            if (reason!=null) {
                state=reason;
                if ("daily_limited".equals(reason)) retry=day.plusDays(1).atStartOfDay(zone).toInstant();
                else if ("rate_limited".equals(reason) || status>=500) {
                    String after=response.headers().getOrDefault("retry-after","");
                    retry=Instant.now().plusSeconds(after.matches("[0-9]{1,6}")?Math.max(2,Long.parseLong(after)):5);
                }
                throw new Rejected(reason);
            }
            state="returned";
            check();
            return response;
        } catch (Rejected rejected) {
            if (!"returned".equals(state)) state=rejected.getMessage();
            throw rejected;
        } finally {
            if ("transport_failed".equals(state)) retry=Instant.now().plusSeconds(5);
            db.finish(a.owner(),a.operationId(),requests,state,retry);
        }
    }

    static String classify(int status,String body) {
        JsonNode data=null;
        if (body.stripLeading().startsWith("{")) {
            try {
                data=SourceReader.JSON.readTree(body);
                if (data.at("/result/structuredContent").isObject()) data=data.at("/result/structuredContent");
                else if (data.at("/result/content/0/text").isString()) {
                    String content=data.at("/result/content/0/text").asString();
                    if (content.stripLeading().startsWith("{")) data=SourceReader.JSON.readTree(content);
                }
            } catch (RuntimeException ignored) { /* HTTP rejection still takes precedence. */ }
        }
        String code=data==null?"":data.path("code").asString("");
        if (status==429 || "4001".equals(code)) return data!=null && "daily_limited".equals(data.path("message").asString(""))
                ?"daily_limited":"rate_limited";
        if (status==401 || status==403) return "permission_denied";
        if (status<200 || status>=300) return status>=300 && status<400?"redirect_rejected":"http_"+status;
        if (data!=null && data.has("code") && !"0".equals(code)) return "business_failure";
        return null;
    }
}
